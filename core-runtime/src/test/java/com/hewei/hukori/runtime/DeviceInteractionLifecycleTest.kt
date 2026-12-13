package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque

class DeviceInteractionLifecycleTest {
    private fun speech(text: String = "hello") = DeviceInteractions.parse(ScriptNode(provider=DeviceInteractions.SPEAK, configuration=mapOf("text" to JsonPrimitive(text))))
    private class Voice : SpeechDriver {
        val said = mutableListOf<String>(); var stops = 0; var closes = 0; var stopFails = false; var closeFails = false
        override fun speak(id: String, plan: SystemControlPlan) { said += id }
        override fun stop() { stops++; check(!stopFails) }
        override fun close() { closes++; check(!closeFails) }
    }
    @Test fun speechWaitsForItsOwnCompletionAndSharesOnlyWhileQueued() {
        val epochs = mutableListOf<Long>(); val queue = SpeechQueue { epochs += it }
        val first = queue.enqueue("a", speech()); val second = queue.enqueue("b", speech())
        val voice = Voice(); val epoch = epochs.single(); queue.ready(epoch, voice)
        assertEquals(listOf("a"), voice.said); assertFalse(first.isDone); assertFalse(second.isDone)
        queue.finished(epoch, "b"); assertFalse(second.isDone)
        queue.finished(epoch, "a"); assertTrue(first.isDone); assertEquals(listOf("a", "b"), voice.said)
        queue.finished(epoch, "a"); assertFalse(second.isDone)
        queue.finished(epoch, "b"); assertTrue(second.isDone); assertEquals(1, voice.closes); assertEquals(0, queue.size)
        val third = queue.enqueue("c", speech()); assertEquals(2, epochs.size); assertFalse(third.isDone)
        queue.close(); assertTrue(third.isCompletedExceptionally)
    }
    @Test fun cancellingOneUtteranceDoesNotFlushWaitingRequests() {
        var epoch = 0L; val queue = SpeechQueue { epoch = it }; val voice = Voice()
        val first = queue.enqueue("a", speech()); queue.ready(epoch, voice)
        val second = queue.enqueue("b", speech()); val third = queue.enqueue("c", speech())
        queue.cancel("b"); assertTrue(second.isCompletedExceptionally); assertEquals(0, voice.stops)
        queue.cancel("a"); assertTrue(first.isCompletedExceptionally); assertEquals(1, voice.stops)
        assertEquals(listOf("a", "c"), voice.said)
        queue.finished(epoch, "a"); assertFalse(third.isDone)
        queue.finished(epoch, "c"); assertTrue(third.isDone); assertEquals(1, voice.closes)
    }
    @Test fun cancellingLastQueuedUtteranceKeepsActiveEngineAndCompletionGeneration() {
        var epoch = 0L; val queue = SpeechQueue { epoch = it }; val voice = Voice()
        val active = queue.enqueue("active", speech()); queue.ready(epoch, voice)
        val waiting = queue.enqueue("waiting", speech())
        queue.cancel("waiting")
        assertTrue(waiting.isCompletedExceptionally)
        assertFalse(active.isDone)
        assertEquals(0, voice.stops); assertEquals(0, voice.closes)
        val next = queue.enqueue("next", speech())
        queue.finished(epoch, "active")
        assertTrue(active.isDone)
        assertEquals("COMPLETED", (active.join() as Map<*, *>)["status"])
        assertEquals(listOf("active", "next"), voice.said)
        assertFalse(next.isDone)
        queue.finished(epoch, "next")
        assertTrue(next.isDone)
        assertEquals("COMPLETED", (next.join() as Map<*, *>)["status"])
        assertEquals(1, voice.closes); assertEquals(0, queue.size)
        queue.close()
    }

    @Test fun speechIpcNeverTurnsAnEmptyExceptionMessageIntoSuccess() {
        assertEquals("", SpeechQueue.failureMessage(null))
        listOf(IllegalStateException(), IllegalArgumentException(""), RuntimeException("   ")).forEach {
            assertTrue(SpeechQueue.failureMessage(it).isNotBlank())
        }
        assertEquals("specific failure", SpeechQueue.failureMessage(IllegalStateException("specific failure")))
        assertEquals(1024, SpeechQueue.failureMessage(IllegalStateException("x".repeat(2048))).length)
    }

    @Test fun initializationFailureAndLateCallbacksReleaseOwners() {
        var epoch = 0L; val queue = SpeechQueue { epoch = it }
        val first = queue.enqueue("a", speech()); val second = queue.enqueue("b", speech())
        queue.ready(epoch, null, IllegalStateException("missing engine"))
        assertTrue(first.isCompletedExceptionally); assertTrue(second.isCompletedExceptionally)
        queue.enqueue("c", speech()); val staleEpoch = epoch; queue.close()
        val late = Voice(); queue.ready(staleEpoch, late); assertEquals(1, late.closes)
    }
    @Test fun cancellingDuringInitializationDoesNotLeaveAnIdleEngine() {
        var epoch = 0L; val queue = SpeechQueue { epoch = it }
        val pending = queue.enqueue("a", speech()); queue.cancel("a")
        assertFalse(pending.isDone) // actual initialization cleanup still owns a resource
        val voice = Voice(); queue.ready(epoch, voice)
        assertTrue(pending.isCompletedExceptionally); assertTrue(voice.said.isEmpty()); assertEquals(1, voice.closes)
    }
    private class Timers {
        data class Timer(val work: () -> Unit, var cancelled: Boolean = false)
        val tasks = ArrayDeque<Timer>()
        fun after(delay: Long, work: () -> Unit): AutoCloseable { check(delay >= 0); val t = Timer(work); tasks.add(t); return AutoCloseable { t.cancelled = true } }
        fun fire() { val t = tasks.removeFirst(); if(!t.cancelled) t.work() }
    }
    @Test fun keySequencesDoNotOverlapAndCancellationReleasesPressedKey() {
        val timers = Timers(); val events = mutableListOf<Pair<Int, String>>()
        val runner = KeySequenceRunner({ code, phase, _ -> events += code to phase; true }, { 10 }, timers::after, { it() })
        val first = runner.submit(4, "LONG", 800, 100) { }
        val second = runner.submit(3, "DOUBLE", 800, 100) { }
        assertEquals(listOf(4 to "DOWN"), events)
        first.cancel(); assertTrue(first.future.isCompletedExceptionally)
        assertEquals(listOf(4 to "DOWN", 4 to "UP", 3 to "DOWN", 3 to "UP"), events)
        timers.fire() // stale long-press timer
        assertFalse(second.future.isDone)
        timers.fire(); assertTrue(second.future.isDone)
        assertEquals(listOf(3 to "DOWN", 3 to "UP"), events.takeLast(2)); runner.close()
    }
    @Test fun longPressRepeatAndUpHaveOneOriginalDownTime() {
        val timers = Timers(); val events = mutableListOf<Pair<String, Long>>()
        val runner = KeySequenceRunner({ _, phase, down -> events += phase to down; true }, { 123L }, timers::after, { it() })
        val job = runner.submit(4, "LONG", 800, 100) { }
        timers.fire(); assertFalse(job.future.isDone); timers.fire(); assertTrue(job.future.isDone)
        assertEquals(listOf("DOWN" to 123L, "LONG" to 123L, "UP" to 123L), events)
    }
    @Test fun refusedDownStillSendsCleanupUpAndDoesNotTryAnotherRoute() {
        val events = mutableListOf<String>(); val timers = Timers()
        val runner = KeySequenceRunner({ _, phase, _ -> events += phase; phase != "DOWN" }, { 1 }, timers::after, { it() })
        val job = runner.submit(4, "SINGLE", 800, 100) { }
        assertTrue(job.future.isCompletedExceptionally); assertEquals(listOf("DOWN", "UP"), events); assertTrue(timers.tasks.isEmpty())
    }
    @Test fun unrelatedBlockingDomainsRemainSeparate() {
        assertEquals(ControlDomain.CLIPBOARD, ControlDomain.of(DeviceInteractions.CLIP_TEXT))
        assertEquals(ControlDomain.CLIPBOARD, ControlDomain.of(DeviceInteractions.WRITE))
        assertEquals(6, listOf(DeviceInteractions.WRITE, DeviceInteractions.SPEAK, DeviceInteractions.MEDIA, DeviceInteractions.VIBRATE, DeviceInteractions.KEY, DeviceInteractions.OPEN).map(ControlDomain::of).distinct().size)
    }
    @Test fun failedStopNeverStartsWaitingAudioAndFailedCloseRemainsOwned() {
        var epoch = 0L; val queue = SpeechQueue { epoch = it }; val voice = Voice()
        val first = queue.enqueue("a", speech()); queue.ready(epoch, voice)
        val second = queue.enqueue("b", speech()); voice.stopFails = true; voice.closeFails = true
        queue.cancel("a")
        assertTrue(first.isCompletedExceptionally); assertTrue(second.isCompletedExceptionally)
        assertEquals(listOf("a"), voice.said)
        assertThrows(IllegalStateException::class.java) { queue.enqueue("c", speech()) }
        assertThrows(RuntimeException::class.java) { queue.close() }
        voice.stopFails = false; voice.closeFails = false; queue.close(); assertTrue(voice.closes >= 3)
    }
    @Test fun failedKeyReleaseBlocksSubsequentKeysUntilExplicitCleanup() {
        val timers = Timers(); val events = mutableListOf<Pair<Int, String>>(); var canRelease = false
        val runner = KeySequenceRunner({ code, phase, _ -> events += code to phase; phase != "UP" || canRelease }, { 1 }, timers::after, { it() })
        val first = runner.submit(4, "LONG", 800, 100) { }
        val second = runner.submit(3, "SINGLE", 800, 100) { }
        first.cancel(); assertTrue(first.future.isCompletedExceptionally); assertTrue(second.future.isCompletedExceptionally)
        assertFalse(events.any { it.first == 3 })
        assertThrows(IllegalStateException::class.java) { runner.submit(3, "SINGLE", 800, 100) { } }
        assertThrows(RuntimeException::class.java) { runner.close() }
        canRelease = true; runner.close(); assertEquals(4 to "UP", events.last())
    }

    @Test fun failedInitializationAndLateCloseKeepTheirCleanupOwners() {
        var epoch = 0L; val queue = SpeechQueue { epoch = it }
        val first = queue.enqueue("a", speech()); val broken = Voice().apply { closeFails = true }
        queue.ready(epoch, broken, IllegalStateException("initialization failed"))
        assertTrue(first.isCompletedExceptionally)
        assertThrows(RuntimeException::class.java) { queue.close() }
        broken.closeFails = false; queue.close()
        val late = Voice().apply { closeFails = true }
        assertThrows(IllegalStateException::class.java) { queue.ready(epoch, late) }
        assertThrows(RuntimeException::class.java) { queue.close() }
        late.closeFails = false; queue.close(); assertTrue(late.closes >= 3)
    }

}
