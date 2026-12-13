package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.RunToken
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class ScreenCaptureRecoveryTest {
    private fun window(id:Int, stamp:Long=0) = ScreenWindowRevision(ScreenWindow(id,0,1,"app",bounds=ScreenRect(0,0,100,100)),stamp)
    private fun checkpoint(vararg windows:ScreenWindowRevision) = ScreenCaptureCheckpoint(windows.maxOfOrNull {it.stamp} ?: 0,windows.toList())
    private fun cached(revision:ScreenWindowRevision) = ScreenCapturedWindow(revision,
        listOf(ScreenNode("node",revision.window.id,revision.window.generation,text="${revision.window.id}:${revision.stamp}")),false,1000)
    private fun attempt(before:ScreenCaptureCheckpoint,after:ScreenCaptureCheckpoint,nodes:List<ScreenNode> = emptyList(),
        issues:List<ScreenIssue> = after.changesSince(before)):ScreenCapturePass = ScreenCapturePass(
        ScreenSnapshot(capturedAt=0,capturedNanos=0,durationNanos=1,userId=0,displayId=0,generation=before.generation,
            windows=before.windows.map {it.window},nodes=nodes,complete=issues.isEmpty(),issues=issues),before,after)

    @Test fun consecutiveInvalidationsRecoverOnlyChangedWindowsAndReturnLatestText() {
        var round=0;val reads=HashMap<Int,Int>();var recovered=0;var state=checkpoint(window(1),window(2))
        var owned:MutableMap<Int,ScreenCapturedWindow>?=null
        val result=ScreenCaptureRecovery.capture(RunToken(),100,now={round.toLong()},recovered={recovered++}) { cache ->
            owned=cache;ScreenCaptureRecovery.retainCurrent(cache,state)
            val before=state
            before.windows.forEach { revision -> if(cache[revision.window.id]==null) {
                reads.merge(revision.window.id,1,Int::plus);cache[revision.window.id]=cached(revision)
            } }
            round++
            if(round<=4)state=checkpoint(window(1,round.toLong()),window(2))
            attempt(before,state,before.windows.flatMap {cache.getValue(it.window.id).nodes})
        }
        assertTrue(result.complete);assertEquals("1:4\n2:0",result.text)
        assertEquals(5,reads[1]);assertEquals(1,reads[2]);assertEquals(4,recovered)
        assertTrue(owned!!.isEmpty())
    }
    @Test fun aNewRequestAlwaysStartsFreshEvenForTheSameWindowAndStamp() {
        repeat(2) {
            ScreenCaptureRecovery.capture(RunToken(),10,now={0}) { cache ->
                assertTrue(cache.isEmpty());val state=checkpoint(window(1));cache[1]=cached(state.windows[0]);attempt(state,state)
            }
        }
    }
    @Test fun earlierWindowChangedWhileLaterWindowWasReadIsDetectedAtFinalCheckpoint() {
        val before=checkpoint(window(1,1),window(2,1))
        val after=checkpoint(window(1,2),window(2,1))
        assertEquals(listOf(1),after.changesSince(before).filter {it.code=="WINDOW_CHANGED"}.map {it.windowId})
        val cache=linkedMapOf(1 to cached(before.windows[0]),2 to cached(before.windows[1]))
        ScreenCaptureRecovery.retainCurrent(cache,after)
        assertEquals(setOf(2),cache.keys)
    }
    @Test fun additionsRemovalsAndOrderingChangesInvalidateTheWholeWindowSet() {
        val a=window(1);val b=window(2)
        for((before,after) in listOf(checkpoint(a) to checkpoint(a,b),checkpoint(a,b) to checkpoint(b),
            checkpoint(a,b) to checkpoint(b,a))) {
            assertTrue(after.changesSince(before).any {it.code=="WINDOWS_CHANGED"})
        }
    }
    @Test fun reusedWindowIdRequiresMatchingTokenConnectionGeometryDisplayAndTransform() {
        val a=window(1).copy(tokenIdentity=ScreenObjectIdentity(Any()),connectionIdentity=ScreenObjectIdentity(Any()),matrix=listOf(1f,0f),
            magnification=ScreenMagnification(1f,0f,0f))
        val candidates=listOf(a.copy(tokenIdentity=ScreenObjectIdentity(Any())),a.copy(connectionIdentity=ScreenObjectIdentity(Any())),a.copy(matrix=listOf(2f,0f)),
            a.copy(magnification=ScreenMagnification(2f,0f,0f)),a.copy(magnification=ScreenMagnification(1f,4f,8f)),
            a.copy(window=a.window.copy(generation=2)),a.copy(window=a.window.copy(displayId=1)),
            a.copy(window=a.window.copy(bounds=ScreenRect(1,1,101,101))))
        for(b in candidates) {
            val cache=linkedMapOf(1 to cached(a));val next=checkpoint(b)
            assertTrue(next.changesSince(checkpoint(a)).any {it.code=="WINDOWS_CHANGED"})
            ScreenCaptureRecovery.retainCurrent(cache,next);assertTrue(cache.isEmpty())
            assertFalse(b.canReuseSubtrees(a))
        }
    }
    @Test fun identitiesCompareReferencesWithoutCallingBorrowedEqualsOrHashCode() {
        class Borrowed {
            override fun equals(other: Any?): Boolean = error("borrowed equals must not run")
            override fun hashCode(): Int = error("borrowed hashCode must not run")
        }
        val a=Borrowed();val first=ScreenObjectIdentity(a)
        assertEquals(first,ScreenObjectIdentity(a))
        assertEquals(first.hashCode(),ScreenObjectIdentity(a).hashCode())
        assertNotEquals(first,ScreenObjectIdentity(Borrowed()))
    }
    @Test fun displayWideEventCannotBeNarrowedByLaterRootedEventOrInvalidateAnotherDisplay() {
        val old=window(1,2)
        val other=window(2,2).copy(window=window(2).window.copy(displayId=1))
        val unscoped=old.copy(stamp=3,displayStamp=3)
        val rooted=unscoped.copy(stamp=4)
        assertFalse(rooted.canReuseSubtrees(old))
        assertTrue(rooted.canReuseSubtrees(unscoped))
        val before=checkpoint(old,other);val after=checkpoint(rooted,other)
        assertEquals(listOf(1),after.changesSince(before).map {it.windowId})
        val cache=linkedMapOf(1 to cached(old),2 to cached(other))
        ScreenCaptureRecovery.retainCurrent(cache,after)
        assertEquals(setOf(2),cache.keys)
    }
    @Test fun magnificationSnapshotKeepsValuesWithoutMutatingOrRetainingBorrowedSpec() {
        val fields=ScreenMagnificationFields(MagnificationFixture::class.java)
        val borrowed=MagnificationFixture()
        val first=fields.snapshot(borrowed)!!
        borrowed.scale=2f;borrowed.offsetX=10f;borrowed.offsetY=20f
        assertEquals(ScreenMagnification(1f,0f,0f),first)
        assertEquals(ScreenMagnification(2f,10f,20f),fields.snapshot(borrowed))
        assertNull(fields.snapshot(null))
    }
    class MagnificationFixture {
        @JvmField var scale=1f
        @JvmField var offsetX=0f
        @JvmField var offsetY=0f
    }
    @Test fun changingUnrelatedGlobalGenerationDoesNotInvalidateSelectedWindows() {
        val state=checkpoint(window(1))
        assertTrue(state.copy(generation=400).changesSince(state).isEmpty())
        val cache=linkedMapOf(1 to cached(state.windows[0]))
        ScreenCaptureRecovery.retainCurrent(cache,state.copy(generation=400));assertEquals(1,cache.size)
    }
    @Test fun changesCoalescedBeforeCaptureDoNotForceRedundantPasses() {
        var passes=0;val state=checkpoint(window(1,200))
        assertTrue(ScreenCaptureRecovery.capture(RunToken(),10,now={0}) { passes++;attempt(state,state) }.complete)
        assertEquals(1,passes)
    }
    @Test fun repeatedIssueWithoutNewInvalidationCannotSpin() {
        var passes=0;val state=checkpoint(window(1))
        val result=ScreenCaptureRecovery.capture(RunToken(),100,now={0}) {
            passes++;attempt(state,state,issues=listOf(ScreenIssue("WINDOW_CHANGED","reported earlier",1)))
        }
        assertFalse(result.complete);assertEquals(1,passes)
    }
    @Test fun theSameInvalidationIsConsumedAtMostOnce() {
        var passes=0
        val before=checkpoint(window(1));val after=checkpoint(window(1,1))
        val result=ScreenCaptureRecovery.capture(RunToken(),100,now={0}) {
            passes++;attempt(before,after)
        }
        assertFalse(result.complete);assertEquals(2,passes)
    }
    @Test fun persistentChangesUseOneDeadlineAndReleaseAllRetainedData() {
        var now=0L;var passes=0;var owned:MutableMap<Int,ScreenCapturedWindow>?=null
        val result=ScreenCaptureRecovery.capture(RunToken(),10,now={now}) { cache ->
            owned=cache;val before=checkpoint(window(1,passes.toLong()));cache[1]=cached(before.windows[0])
            passes++;now+=3;attempt(before,checkpoint(window(1,passes.toLong())))
        }
        assertFalse(result.complete);assertEquals(4,passes);assertTrue(owned!!.isEmpty())
    }
    @Test fun nodeMemoryMissingAndEnhancementFailuresAreNotHiddenByWindowChanges() {
        for(code in listOf("NODE_BUDGET","MEMORY_BUDGET","MISSING_NODE","MISSING_CONNECTION","READ_FAILED","ENHANCEMENT_FAILED","TIMEOUT")) {
            var passes=0;val before=checkpoint(window(1));val after=checkpoint(window(1,1))
            val result=ScreenCaptureRecovery.capture(RunToken(),100,now={0}) {
                passes++;attempt(before,after,issues=after.changesSince(before)+ScreenIssue(code,"hard failure",1))
            }
            assertFalse(result.complete);assertEquals(1,passes);assertTrue(result.issues.any {it.code==code})
        }
    }
    @Test fun cancellationAndSourceFailureReleaseTheSessionWithoutStartingMoreWork() {
        for(cancel in listOf(false,true)) {
            val token=RunToken();var passes=0;var owned:MutableMap<Int,ScreenCapturedWindow>?=null
            val expectedException: Class<out RuntimeException> = if (cancel) {
                CancellationException::class.java
            } else {
                IllegalStateException::class.java
            }
            assertThrows(expectedException) {
                ScreenCaptureRecovery.capture(token,100,now={0}) { cache ->
                    owned=cache;passes++;val state=checkpoint(window(1));cache[1]=cached(state.windows[0])
                    if(cancel) {token.cancelled=true;attempt(state,state)} else error("source replaced")
                }
            }
            assertEquals(1,passes);assertTrue(owned!!.isEmpty())
        }
    }
    @Test fun cancellationBetweenInvalidationAndNextPassIsObserved() {
        val token=RunToken();var passes=0
        assertThrows(CancellationException::class.java) {
            ScreenCaptureRecovery.capture(token,100,now={0},recovered={token.cancelled=true}) {
                passes++;attempt(checkpoint(window(1)),checkpoint(window(1,1)))
            }
        }
        assertEquals(1,passes)
    }
    @Test fun productionEngineAndTextActionKeepOneLeaseAcrossMoreThanTwoInvalidations() {
        var active=false;var captures=0;var passes=0
        val port=object:com.hewei.hukori.runtime.ScreenContentPort {
            override fun setInterests(queries:List<ScreenQuery>,changed:(com.hewei.hukori.runtime.ScreenChange)->Unit) {active=queries.isNotEmpty()}
            override fun capture(query:ScreenQuery,token:RunToken):ScreenSnapshot {
                captures++
                return ScreenCaptureRecovery.capture(token,100,now={passes.toLong()}) { retained ->
                    assertTrue(active)
                    val before=checkpoint(window(1,passes.toLong()));passes++
                    val after=if(passes<5)checkpoint(window(1,passes.toLong())) else before
                    retained[1]=cached(before.windows[0])
                    attempt(before,after,retained.getValue(1).nodes)
                }
            }
            override fun isInteractive()=true
            override fun close() { }
        }
        val engine=com.hewei.hukori.runtime.ScreenContentEngine(port)
        val handlers=com.hewei.hukori.runtime.CapabilityHandlers()
        com.hewei.hukori.runtime.ScreenContentRuntime.register(handlers,engine) { }
        val action=handlers.prepare(ScriptNode(provider=ScreenContent.READ,configuration=mapOf("output" to kotlinx.serialization.json.JsonPrimitive("TEXT"))))!!
        try {
            assertEquals("1:4",action.execute(emptyMap(),RunToken()))
            assertEquals(1,captures);assertEquals(5,passes);assertFalse(active);assertTrue(engine.isIdle())
        } finally {engine.close()}
    }

}
