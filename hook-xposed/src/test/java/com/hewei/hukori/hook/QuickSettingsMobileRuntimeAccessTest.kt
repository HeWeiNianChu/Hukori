package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class QuickSettingsMobileRuntimeAccessTest {
    private class World {
        val gate = GenerationGate()
        val events = ArrayList<String>()
        var allowed = true
        var currentUser = 10
        var cleared = false
        var platform: () -> IntArray = {
            check(cleared); check(gate.active == 1L); intArrayOf(5, 1)
        }
        val source = QuickSettingsMobileRuntimeAccess(
            { events += "caller"; check(allowed) { "wrong_caller" } },
            { events += "user"; check(it == currentUser) { "wrong_user" } },
            { events += "clear"; cleared = true; 19L },
            { token -> assertEquals(19L, token); events += "restore"; cleared = false },
            { check(gate.enter()); events += "retain"; AutoCloseable { events += "release"; gate.leave() } },
            { events += "phone"; platform() })
    }

    @Test fun authenticatesAndChecksUserBeforeAndAfterPhoneRead() {
        val w = World()
        assertArrayEquals(intArrayOf(5, 1), w.source.read(10))
        assertEquals(listOf("caller", "retain", "user", "clear", "phone", "user", "restore", "release"), w.events)
        assertFalse(w.cleared); assertEquals(0L, w.gate.active)
    }

    @Test fun wrongCallerAndUserCannotReachPhoneOrClearIdentity() {
        val w = World(); w.platform = { error("must not reach phone") }
        assertThrows(IllegalArgumentException::class.java) { w.source.read(-1) }
        assertTrue(w.events.isEmpty())
        w.allowed = false
        assertEquals("wrong_caller", assertThrows(IllegalStateException::class.java) { w.source.read(10) }.message)
        assertEquals(listOf("caller"), w.events)
        w.allowed = true; w.events.clear()
        assertEquals("wrong_user", assertThrows(IllegalStateException::class.java) { w.source.read(11) }.message)
        assertEquals(listOf("caller", "retain", "user", "release"), w.events)
        assertFalse(w.cleared); assertEquals(0L, w.gate.active)
    }

    @Test fun originalFailureAndUserSwitchRestoreIdentityAndReleaseGeneration() {
        val w = World(); val original = SecurityException("phone denied")
        w.platform = { throw original }
        assertSame(original, assertThrows(SecurityException::class.java) { w.source.read(10) })
        assertFalse(w.cleared); assertEquals(0L, w.gate.active)
        w.platform = { w.currentUser = 11; intArrayOf(5, 1) }
        assertEquals("wrong_user", assertThrows(IllegalStateException::class.java) { w.source.read(10) }.message)
        assertFalse(w.cleared); assertEquals(0L, w.gate.active)
    }

    @Test fun generationStaysOwnedThroughBlockedRemoteCallAndIdentityRestoration() {
        val w = World(); val entered = CountDownLatch(1); val finish = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        w.platform = { entered.countDown(); check(finish.await(5, TimeUnit.SECONDS)); intArrayOf(-1, -1) }
        try {
            val result = executor.submit<IntArray> { w.source.read(10) }
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertEquals(1L, w.gate.active)
            assertTrue(w.gate.pause()); assertFalse(w.gate.accepting); assertEquals(1L, w.gate.active)
            finish.countDown(); assertArrayEquals(intArrayOf(-1, -1), result.get(5, TimeUnit.SECONDS))
            assertFalse(w.cleared); assertEquals(0L, w.gate.active)
        } finally { finish.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)) }
    }
    @Test fun activeOnlyForwardUsesTheSameCallerUserIdentityAndGenerationBoundary() {
        val gate = GenerationGate(); val events = ArrayList<String>(); var current = 10
        val source = QuickSettingsMobileRuntimeAccess(
            { events += "caller" }, { check(it == current); events += "user" },
            { events += "clear"; 7L }, { assertEquals(7L, it); events += "restore" },
            { check(gate.enter()); AutoCloseable { gate.leave(); events += "release" } },
            { events += "phone"; 5 })
        assertEquals(5, source.read(10)); assertEquals(0L, gate.active)
        assertEquals(listOf("caller", "user", "clear", "phone", "user", "restore", "release"), events)
        current = 11; assertThrows(IllegalStateException::class.java) { source.read(10) }
        assertEquals(0L, gate.active)
    }

}
