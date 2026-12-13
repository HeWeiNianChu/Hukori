package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import org.junit.Assert.*
import org.junit.Test

class NotificationCallbackDispatchTest {
    private class Queue : Executor {
        val work=ArrayDeque<Runnable>()
        override fun execute(command:Runnable) { work.addLast(command) }
        fun runNext() { work.removeFirst().run() }
    }

    @Test fun queuedClickAndPublicationKeepTheSharedGenerationBusyUntilBothExit() {
        val gate=GenerationGate();val queue=Queue();var ran=0;var finished=0
        gate.withLease {
            assertTrue(dispatchNotificationCallback(gate,queue,{
                assertEquals(2L,gate.active);finished++
            }) { ran++ })
            assertTrue(gate.pause());assertEquals(2L,gate.active);assertFalse(gate.enter())
            assertEquals(0,ran);assertEquals(0,finished)
            queue.runNext()
            assertEquals(1,ran);assertEquals(1,finished);assertEquals(1L,gate.active)
        }
        assertEquals(0L,gate.active)
    }

    @Test fun retiringGenerationFinishesBroadcastWithoutQueuingOrExecutingIt() {
        val gate=GenerationGate();val queue=Queue();var finished=0
        gate.pause()
        assertFalse(dispatchNotificationCallback(gate,queue,{ finished++ }) { fail("retired work must not run") })
        assertEquals(1,finished);assertTrue(queue.work.isEmpty());assertEquals(0L,gate.active)
    }

    @Test fun queueRejectionReleasesTheBroadcastAndGenerationLease() {
        val gate=GenerationGate();var finished=0
        val failure=RejectedExecutionException("full")
        val thrown=runCatching { dispatchNotificationCallback(gate,Executor { throw failure },{ finished++ }) {} }.exceptionOrNull()
        assertSame(failure,thrown);assertEquals(1,finished);assertEquals(0L,gate.active)
    }

    @Test fun queuedCallbackFailureStillFinishesAndReleasesItsLease() {
        val gate=GenerationGate();val queue=Queue();var finished=0
        val failure=IllegalStateException("callback")
        dispatchNotificationCallback(gate,queue,{ finished++ }) { throw failure }
        assertSame(failure,runCatching { queue.runNext() }.exceptionOrNull())
        assertEquals(1,finished);assertEquals(0L,gate.active)
    }

    @Test fun inlineExecutorFailureCannotFinishOrReleaseTwice() {
        val gate=GenerationGate();var finished=0
        val failure=IllegalStateException("inline")
        val thrown=runCatching { dispatchNotificationCallback(gate,Executor { it.run() },{ finished++ }) { throw failure } }.exceptionOrNull()
        assertSame(failure,thrown);assertEquals(1,finished);assertEquals(0L,gate.active)
    }

    @Test fun failedBroadcastFinishStillReleasesItsLease() {
        val gate=GenerationGate();val queue=Queue();var finished=0
        val failure=IllegalStateException("finish")
        dispatchNotificationCallback(gate,queue,{ finished++;throw failure }) {}
        assertSame(failure,runCatching { queue.runNext() }.exceptionOrNull())
        assertEquals(1,finished);assertEquals(0L,gate.active)
    }
}
