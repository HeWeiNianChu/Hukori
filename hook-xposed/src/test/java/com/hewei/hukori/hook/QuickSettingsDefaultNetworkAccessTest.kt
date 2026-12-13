package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class QuickSettingsDefaultNetworkAccessTest {
    private class World {
        val fixture = QuickSettingsWifiFixture()
        val events = ArrayList<String>()
        val leases = AtomicInteger()
        var activeUser = 10
        var uid = 10123
        var authenticated = true
        val reader = QuickSettingsDefaultNetworkAccess(SystemBarMembers(fixture.loader), fixture.manager,
            { events += "caller"; check(authenticated) },
            { user -> events += "user:$user"; check(user == activeUser) },
            { events += "uid:$uid"; uid },
            { events += "clear"; uid = 1000; 47L },
            { identity -> assertEquals(47L, identity); events += "restore"; uid = 10123 },
            { events += "retain"; leases.incrementAndGet(); AutoCloseable { events += "release"; leases.decrementAndGet() } })
    }
    @Test fun runtimeUsesActualCallerUidAndRestoresItsIdentity() {
        val w = World()
        w.fixture.privilegedRead = { uid, ignoreBlocked ->
            assertEquals(10123, uid); assertTrue(ignoreBlocked); assertEquals(1000, w.uid)
            assertEquals(1, w.leases.get()); w.events += "query"; w.fixture.network
        }
        assertSame(w.fixture.network, w.reader.read(10))
        assertEquals(listOf("caller", "uid:10123", "retain", "user:10", "clear", "query", "user:10", "restore", "release"), w.events)
        assertEquals(0, w.leases.get()); assertEquals(10123, w.uid)
        w.fixture.privilegedRead = { _, _ -> null }; assertNull(w.reader.read(10))
    }
    @Test fun callerAndUserRejectionDoNotQueryOrClearIdentity() {
        val w = World(); w.authenticated = false
        assertThrows(IllegalStateException::class.java) { w.reader.read(10) }
        assertEquals(listOf("caller"), w.events); w.events.clear(); w.authenticated = true
        assertThrows(IllegalStateException::class.java) { w.reader.read(11) }
        assertFalse("clear" in w.events); assertEquals(0, w.leases.get())
        w.events.clear(); assertThrows(IllegalArgumentException::class.java) { w.reader.read(-1) }; assertTrue(w.events.isEmpty())
    }
    @Test fun originalFailureAndUserSwitchReleaseOnlyAfterTheCallReturns() {
        val w = World(); val failure = SecurityException("network service denied")
        w.fixture.privilegedRead = { _, _ -> throw failure }
        assertSame(failure, assertThrows(SecurityException::class.java) { w.reader.read(10) })
        assertEquals(10123, w.uid); assertEquals(0, w.leases.get())
        w.fixture.privilegedRead = { _, _ -> w.activeUser = 11; w.fixture.network }
        assertThrows(IllegalStateException::class.java) { w.reader.read(10) }
        assertEquals(10123, w.uid); assertEquals(0, w.leases.get())
    }
    @Test fun blockedPlatformQueryKeepsTheGenerationLeaseUntilRealExit() {
        val w = World(); val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        w.fixture.privilegedRead = { _, _ -> entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); w.fixture.network }
        try {
            val result = executor.submit<Any?> { w.reader.read(10) }
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertEquals(1, w.leases.get()); assertFalse(result.isDone)
            release.countDown(); assertSame(w.fixture.network, result.get(5, TimeUnit.SECONDS)); assertEquals(0, w.leases.get())
        } finally { release.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)) }
    }
}
