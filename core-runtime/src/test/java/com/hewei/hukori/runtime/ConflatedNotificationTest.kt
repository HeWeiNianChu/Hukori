package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

class ConflatedNotificationTest {
    @Test fun aTerminalUpdateDuringDeliveryGetsAnotherNotification() {
        val queue = ArrayDeque<Runnable>()
        var deliveries = 0
        lateinit var signal: ConflatedNotification
        signal = ConflatedNotification(Executor(queue::add)) {
            deliveries++
            if (deliveries == 1) signal.signal()
        }
        repeat(100) { signal.signal() }
        assertEquals(1, queue.size)
        queue.remove().run()
        assertEquals(2, deliveries)
        assertTrue(queue.isEmpty())
        signal.signal(); queue.remove().run()
        assertEquals(3, deliveries)
    }
    @Test fun rejectedExecutorDoesNotPermanentlyCloseTheNotificationGate() {
        var reject = true; var deliveries = 0
        val signal = ConflatedNotification(Executor { if (reject) throw RejectedExecutionException() else it.run() }) { deliveries++ }
        signal.signal(); reject = false; signal.signal()
        assertEquals(1, deliveries)
    }
}
