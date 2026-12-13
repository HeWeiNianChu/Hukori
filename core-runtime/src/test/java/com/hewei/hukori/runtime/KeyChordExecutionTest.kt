package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.CancellationException

class KeyChordExecutionTest {
    private fun spec(vararg codes: Int, hold: String = "0", display: String = "0") = KeyChordActionSpec(
        members = codes.mapIndexed { index, code -> KeyMember(id = "k$index", button = KeyButton(code = code)) }, holdMs = hold, displayId = display)
    private open class Session : KeyChordSession {
        val events = CopyOnWriteArrayList<ChordKeyEvent>()
        val closed = CountDownLatch(1)
        var now = 100L
        var accept: (ChordKeyEvent) -> Boolean = { true }
        override fun uptimeMillis() = now++
        override fun send(event: ChordKeyEvent): Boolean { events += event; return accept(event) }
        override fun close() { closed.countDown() }
    }
    @Test fun orderedDownReverseUpAndBothSidesKeepGenericModifiers() = runBlocking {
        val s = Session()
        val result = KeyChordExecution.perform(spec(113, 114, 59, 31), s) {}
        assertEquals(listOf(113,114,59,31,31,59,114,113), s.events.map { it.keyCode })
        assertEquals(listOf(true,true,true,true,false,false,false,false), s.events.map { it.down })
        assertEquals(listOf(0,0x3000,0x7000,0x7041,0x7041,0x7041,0x7000,0x3000), s.events.map { it.metaState })
        assertEquals(1, s.events.map { it.downTime }.distinct().size)
        assertTrue(s.events.zipWithNext().all { (a,b) -> b.eventTime >= a.eventTime })
        assertEquals(4, result["released"]); assertEquals("DISPATCHED", result["status"])
        assertEquals(0x770ff, KeyChordModifiers.state(listOf(57,58,59,60,63,113,114,117,118,119)))
    }
    @Test fun rejectionReleasesAcceptedKeysButDoesNotInventARejectedPress() = runBlocking {
        val s = Session().apply { accept = { !it.down || it.keyCode != 31 } }
        val error = runCatching { KeyChordExecution.perform(spec(113,31), s) {} }.exceptionOrNull() as InputActionFailure
        assertEquals("PARTIAL", error.phase); assertEquals(1, error.completed)
        assertEquals(listOf(true to 113,true to 31,false to 113), s.events.map { it.down to it.keyCode })
    }
    @Test fun unknownSubmissionIsNotReplayedAndReleaseFailuresDoNotSkipOtherKeys() = runBlocking {
        val s = Session().apply { accept = { event ->
            if(event.keyCode == 31) error(if(event.down) "unknown" else "release failed")
            true
        } }
        val error = runCatching { KeyChordExecution.perform(spec(113,31), s) {} }.exceptionOrNull() as InputActionFailure
        assertEquals("UNKNOWN", error.phase); assertEquals(1, error.suppressed.size)
        assertEquals(listOf(true to 113,true to 31,false to 31,false to 113), s.events.map { it.down to it.keyCode })
    }
    @Test fun failureOrCancellationAtEveryDownPositionAlwaysReleasesTheOwnedPrefix() = runBlocking {
        val keys = listOf(113, 59, 57, 31)
        for(failAt in keys.indices) {
            val rejected = Session().apply { accept = { !it.down || it.keyCode != keys[failAt] } }
            val refusal = runCatching { KeyChordExecution.perform(spec(*keys.toIntArray()), rejected) {} }.exceptionOrNull() as InputActionFailure
            assertEquals(failAt, refusal.completed)
            assertEquals(keys.take(failAt).reversed(), rejected.events.filterNot { it.down }.map { it.keyCode })
            val unknown = Session().apply { accept = { if(it.down && it.keyCode == keys[failAt]) error("unknown"); true } }
            val error = runCatching { KeyChordExecution.perform(spec(*keys.toIntArray()), unknown) {} }.exceptionOrNull() as InputActionFailure
            assertEquals("UNKNOWN", error.phase)
            assertEquals(keys.take(failAt + 1).reversed(), unknown.events.filterNot { it.down }.map { it.keyCode })
            val cancelled = Session(); var checks = 0
            assertTrue(runCatching { KeyChordExecution.perform(spec(*keys.toIntArray()), cancelled) {
                if(checks++ == failAt) throw CancellationException("cancelled at $failAt")
            } }.exceptionOrNull() is CancellationException)
            assertEquals(keys.take(failAt).reversed(), cancelled.events.filterNot { it.down }.map { it.keyCode })
        }
    }
    @Test fun failureAtEveryUpPositionContinuesCleanupAndRepeatedThrowableDoesNotSelfSuppress() = runBlocking {
        val keys = listOf(113, 59, 57, 31)
        for(code in keys) {
            val s = Session().apply { accept = { it.down || it.keyCode != code } }
            assertTrue(runCatching { KeyChordExecution.perform(spec(*keys.toIntArray()), s) {} }.isFailure)
            assertEquals(keys.reversed(), s.events.filterNot { it.down }.map { it.keyCode })
        }
        val failure = IllegalStateException("same platform failure")
        val s = Session().apply { accept = { if(!it.down) throw failure; true } }; var checks = 0
        val actual = runCatching { KeyChordExecution.perform(spec(*keys.toIntArray()), s) { if(++checks == 5) throw failure } }.exceptionOrNull()
        assertSame(failure, actual)
        assertEquals(keys.reversed(), s.events.filterNot { it.down }.map { it.keyCode })
    }
    @Test fun cancelDuringHoldStillReleasesAllKeysAndClosesTheSession() {
        val down = CountDownLatch(2); val s = Session().apply { accept = { if(it.down) down.countDown(); true } }
        val port = object : InputPort {
            override fun open(spec: InputActionSpec, token: RunToken): InputSession = error("unused")
            override fun openChord(spec: KeyChordActionSpec, token: RunToken) = s
        }
        val runtime = InputRuntime(port)
        try {
            val parent = RunToken(); val action = runtime.execute(spec(113,31,hold = "60000"), parent)
            assertTrue(down.await(2,TimeUnit.SECONDS)); parent.cancelled = true
            assertThrows(CancellationException::class.java) { action.future.join() }
            assertTrue(s.closed.await(2,TimeUnit.SECONDS))
            assertEquals(listOf(false to 31,false to 113), s.events.takeLast(2).map { it.down to it.keyCode })
        } finally { runtime.close(); assertTrue(runtime.awaitClosed(2000)) }
    }
    @Test fun sameDisplayWaitsForTrueRetirementWhileOtherDisplayAndFailureNotificationProceed() {
        val entered = CountDownLatch(1); val retired = CompletableDeferred<Unit>(); val order = CopyOnWriteArrayList<String>()
        val first = object : Session() { override suspend fun awaitRetired() = retired.await() }.apply {
            accept = { event -> order += "first:${event.down}"; if(event.down) { entered.countDown(); error("unknown") }; true }
        }
        val second = Session().apply { accept = { order += "second"; true } }
        val other = Session()
        var sameOpens = 0
        val port = object : InputPort {
            override fun open(spec: InputActionSpec, token: RunToken): InputSession = error("unused")
            override fun openChord(spec: KeyChordActionSpec, token: RunToken): KeyChordSession =
                if(spec.displayId == "1") other else if(sameOpens++ == 0) first else second
        }
        val runtime = InputRuntime(port)
        try {
            val a = runtime.execute(spec(113), RunToken()); assertTrue(entered.await(2,TimeUnit.SECONDS))
            assertThrows(ExecutionException::class.java) { a.future.get(2,TimeUnit.SECONDS) }
            val b = runtime.execute(spec(31), RunToken()); val c = runtime.execute(spec(29, display = "1"), RunToken())
            c.future.get(2,TimeUnit.SECONDS); assertEquals(1,sameOpens); assertFalse(b.future.isDone)
            retired.complete(Unit); b.future.get(2,TimeUnit.SECONDS)
            assertEquals(2,sameOpens); assertTrue(order.indexOf("second") > order.indexOf("first:false"))
        } finally { retired.complete(Unit); runtime.close(); assertTrue(runtime.awaitClosed(2000)) }
    }
}
