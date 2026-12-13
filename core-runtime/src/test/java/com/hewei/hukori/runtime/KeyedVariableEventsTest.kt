package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class KeyedVariableEventsTest {
    @Test fun unusedAndBusyWorkersReportPhysicalClosure() {
        val unused=KeyedVariableEvents()
        assertFalse(unused.awaitClosed(0))
        unused.close()
        assertTrue(unused.awaitClosed(0))
        val active=KeyedVariableEvents();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        try {
            active.subscribe("",setOf("key")) { entered.countDown();release.await() }
            active.signal("","key",1)
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            active.close()
            assertFalse(active.awaitClosed(0))
            release.countDown()
            assertTrue(active.awaitClosed(3000))
        } finally { release.countDown();active.close();assertTrue(active.awaitClosed(3000)) }
    }
    @Test fun concurrentRegistrationAndShutdownRetainNoKeys() {
        val workers=Executors.newFixedThreadPool(2)
        val names=(0 until 128).map { "key$it" }.toSet()
        try {
            repeat(500) {
                val events=KeyedVariableEvents();val start=CountDownLatch(1)
                val registering=workers.submit { start.await();runCatching { events.subscribe("",names) {} }.onFailure { check(it is IllegalStateException) } }
                val closing=workers.submit { start.await();events.close() }
                start.countDown();registering.get(3,TimeUnit.SECONDS);closing.get(3,TimeUnit.SECONDS)
                assertEquals("Closed subscriptions retained callback keys",0,events.retainedKeyCount)
                assertThrows(IllegalStateException::class.java) { events.subscribe("",names) {} }
            }
        } finally { workers.shutdownNow();assertTrue(workers.awaitTermination(3,TimeUnit.SECONDS)) }
    }
}
