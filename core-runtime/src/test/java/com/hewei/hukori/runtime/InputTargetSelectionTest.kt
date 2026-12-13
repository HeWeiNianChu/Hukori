package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.regex.Pattern

/** Host regex parity and real event/cancellation orchestration; no device regex stress. */
class InputTargetSelectionTest {
    private fun node(id: String, text: String?, hint: String? = null, description: String? = null, editable: Boolean = true) =
        ScreenNode(id,1,3,text=text,hintText=hint,contentDescription=description,editable=editable,order=id.toInt())
    private fun snapshot(nodes: List<ScreenNode>, stamp: Long = 1) = ScreenSnapshot(capturedAt=0,capturedNanos=stamp,
        durationNanos=0,userId=0,displayId=0,generation=1,
        windows=listOf(ScreenWindow(1,0,3,bounds=ScreenRect(0,0,100,100))),nodes=nodes)
    private fun target(text: TextMatchSpec = TextMatchSpec(listOf("a.*"),TextMatchMode.REGEX_FULL),
                       description: TextMatchSpec = TextMatchSpec()) = InputTargetSpec(kind=InputTargetKind.NODE,text=text,description=description)
    private fun evaluator(calls: AtomicInteger = AtomicInteger()) = InputTargetSelection { user,raw,_ ->
        assertEquals(0,user); calls.incrementAndGet()
        val value=InputTargetMatchProtocol.evaluate(raw,LinkedHashMap<String,Pattern>())
        PendingAction(CompletableFuture.completedFuture(CapabilityRules.plain(value))) {}
    }
    @Test fun literalSelectorsStayLocalAndDoNotStartAnIsolatedProcess() {
        val selector=InputTargetSelection { _,_,_->error("literal matcher must remain local") }
        val source=snapshot(listOf(node("1","alpha"),node("2","beta")))
        for(mode in listOf(TextMatchMode.EXACT,TextMatchMode.CONTAINS))
            assertEquals("1",selector.select(source,target(TextMatchSpec(listOf("alpha"),mode)),true,false,RunToken())?.id)
    }
    @Test fun isolatedRegexKeepsFullContainsAnyAllAndHintDescriptionSemantics() {
        val source=snapshot(listOf(node("1","alpha","unused","item 12"),node("2","","beta","item 34"),node("3",null,null,null)))
        for(mode in listOf(TextMatchMode.REGEX_FULL,TextMatchMode.REGEX_CONTAINS))
            for(combination in MatchCombination.entries) {
                val spec=target(TextMatchSpec(listOf(".*a.*","^alpha$"),mode,combination),
                    TextMatchSpec(listOf("item (\\d+)"),TextMatchMode.REGEX_FULL))
                val expected=InputTargetSelector(spec).select(source,true)
                assertEquals(expected,evaluator().select(source,spec,true,false,RunToken()))
            }
        assertEquals("2",evaluator().select(source,target(TextMatchSpec(listOf("(?<=be)ta"),TextMatchMode.REGEX_CONTAINS)),true,false,RunToken())?.id)
        assertNull(evaluator().select(source,target(TextMatchSpec(listOf("missing"),TextMatchMode.REGEX_FULL)),true,false,RunToken()))
    }
    @Test fun batchBoundariesPreserveAllCandidatesOrderingAndEditorAmbiguity() {
        val nodes=(1..300).map { node(it.toString(),"alpha") };val source=snapshot(nodes)
        val calls=AtomicInteger();val selector=evaluator(calls)
        assertEquals("257",selector.select(source,target().copy(index=257),true,false,RunToken())?.id)
        assertEquals(3,calls.get())
        assertThrows(IllegalArgumentException::class.java) { selector.select(source,target(),false,true,RunToken()) }
        val notEditable=snapshot(listOf(node("1","alpha",editable=false)))
        assertThrows(IllegalArgumentException::class.java) { selector.select(notEditable,target(),false,true,RunToken()) }
        assertNull(selector.select(notEditable,target(),true,false,RunToken()))
    }
    @Test fun malformedRegexOversizedWholeRowsAndInvalidRepliesFailExplicitly() {
        val source=snapshot(listOf(node("1","alpha")))
        assertThrows(java.util.regex.PatternSyntaxException::class.java) {
            evaluator().select(source,target(TextMatchSpec(listOf("["),TextMatchMode.REGEX_FULL)),false,true,RunToken())
        }
        assertThrows(java.util.regex.PatternSyntaxException::class.java) {
            evaluator().select(snapshot(emptyList()),target(TextMatchSpec(listOf("["),TextMatchMode.REGEX_FULL)),false,true,RunToken())
        }
        val calls=AtomicInteger()
        assertThrows(IllegalArgumentException::class.java) {
            evaluator(calls).select(snapshot(listOf(node("1","a".repeat(InputTargetMatchProtocol.MAX_WIRE_BYTES)))),target(),false,true,RunToken())
        }
        assertEquals(0,calls.get())
        val partial=InputTargetSelection { _,_,_->PendingAction(CompletableFuture.completedFuture(mapOf("evaluated" to 0,"matches" to emptyList<Int>())) ){} }
        assertThrows(IllegalArgumentException::class.java) { partial.select(source,target(),false,true,RunToken()) }
        for(value in listOf<Any>(listOf(0,0),listOf(-1),listOf(1),listOf(0.5),"0",listOf("0"))) {
            val selector=InputTargetSelection { _,_,_->PendingAction(CompletableFuture.completedFuture(mapOf("evaluated" to 1, "matches" to value))){} }
            assertThrows(IllegalArgumentException::class.java) {
                try { selector.select(source,target(),false,true,RunToken()) }
                catch(error:IllegalStateException) { throw IllegalArgumentException(error) }
            }
        }
    }
    @Test fun olderMatchedSnapshotCannotWinAfterANewerRealEventArrives() {
        val executor=Executors.newSingleThreadExecutor();val entered=CountDownLatch(1)
        val first=CompletableFuture<Any?>();val calls=AtomicInteger()
        val selector=InputTargetSelection { _,raw,_ ->
            if(calls.incrementAndGet()==1) {entered.countDown();PendingAction(first){}}
            else PendingAction(CompletableFuture.completedFuture(CapabilityRules.plain(InputTargetMatchProtocol.evaluate(raw,LinkedHashMap())))){}
        }
        try { InputTargetSnapshots().use { snapshots ->
            snapshots.publish(snapshot(listOf(node("1","alpha")),1))
            val spec=target().copy(waitMs=0)
            val result=executor.submit<Pair<ScreenSnapshot,ScreenNode>> {
                snapshots.awaitSelected(spec,RunToken(),InputTargetGuard {true}) { selector.select(it,spec,false,true,RunToken()) }
            }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            // Publishing never waits for the worker's regex result.
            snapshots.publish(snapshot(listOf(node("2","alpha")),2));assertFalse(result.isDone)
            first.complete(mapOf("evaluated" to 1,"matches" to listOf(0)))
            assertEquals("2",result.get(2,TimeUnit.SECONDS).second.id);assertEquals(2,calls.get())
        } } finally { first.completeExceptionally(CancellationException());executor.shutdownNow();assertTrue(executor.awaitTermination(2,TimeUnit.SECONDS)) }
    }
    @Test fun parentCancellationSignalsOnlyTheOwnedMatchAndDoesNotRetry() {
        val executor=Executors.newSingleThreadExecutor();val entered=CountDownLatch(1);val cancelled=CountDownLatch(1)
        val pending=CompletableFuture<Any?>();val parent=RunToken();val calls=AtomicInteger()
        val selector=InputTargetSelection { _,_,token ->
            calls.incrementAndGet();token.onCancellation {cancelled.countDown()};entered.countDown();PendingAction(pending){}
        }
        try {
            val result=executor.submit {selector.select(snapshot(listOf(node("1","alpha"))),target(),false,true,parent)}
            assertTrue(entered.await(2,TimeUnit.SECONDS));parent.cancelled=true
            assertTrue(cancelled.await(2,TimeUnit.SECONDS))
            assertTrue(assertThrows(ExecutionException::class.java){result.get(2,TimeUnit.SECONDS)}.cause is CancellationException)
            assertEquals(1,calls.get());assertFalse(pending.isDone)
        } finally {pending.complete(mapOf("evaluated" to 1,"matches" to listOf(0)));executor.shutdownNow();assertTrue(executor.awaitTermination(2,TimeUnit.SECONDS))}
    }
}
