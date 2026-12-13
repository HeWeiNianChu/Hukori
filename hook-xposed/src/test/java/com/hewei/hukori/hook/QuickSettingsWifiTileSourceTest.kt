package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class QuickSettingsWifiTileSourceTest {
    private fun read(w: QuickSettingsWifiFixture): Int {
        val calls = QuickSettingsForeignCalls(SystemBarMembers(w.loader))
        try { return calls.first(Dispatchers.Unconfined) { w.reader().flow(w.source, 10) }.result.get(2, TimeUnit.SECONDS) as Int }
        finally { calls.close(); assertTrue(calls.awaitClosed(2000)) }
    }
    @Test fun originalModelProjectionPreservesEthernetAndLocalTogglePrecedence() {
        val w = QuickSettingsWifiFixture(); w.readNetwork = { user -> assertEquals(10, user); w.network }
        for (wired in listOf(false, true)) for (wifi in listOf(false, true)) {
            w.defaults(wired, wifi)
            for (toggle in listOf(w.normal, w.pausing, w.scanning)) {
                w.toggle.value = toggle
                assertEquals(when { wired -> 2; toggle === w.pausing -> 1; toggle === w.scanning -> 2; wifi -> 2; else -> 1 }, read(w))
                assertSame(w.caps, w.lastCaps)
            }
        }
        assertEquals(12, w.boundReads); assertEquals(24, w.networkReads); assertEquals(12, w.capabilityReads); assertEquals(12, w.maps)
        // A disconnected default is an explicit null passed to the original transform, not a timeout.
        w.readNetwork = { null }; w.defaults(false, false); w.toggle.value = w.normal
        assertEquals(1, read(w)); assertNull(w.lastCaps); assertEquals(12, w.capabilityReads)
    }
    @Test fun missingCapsUnknownToggleAndExcessiveUnderlyingInputAreUnavailable() {
        val w = QuickSettingsWifiFixture(); w.readCaps = { null }
        assertTrue(assertThrows(ExecutionException::class.java) { read(w) }.cause is CapabilityUnavailable); assertEquals(0, w.maps)
        w.readCaps = { w.caps }; w.toggle.value = Any()
        assertTrue(assertThrows(ExecutionException::class.java) { read(w) }.cause is CapabilityUnavailable)
        w.toggle.value = w.normal; w.put(w.caps, "underlying", List(257) { w.network })
        assertTrue(assertThrows(ExecutionException::class.java) { read(w) }.cause is CapabilityUnavailable); assertEquals(0, w.maps)
        w.put(w.caps, "underlying", listOf(Any()))
        assertTrue(assertThrows(ExecutionException::class.java) { read(w) }.cause is CapabilityUnavailable); assertEquals(0, w.maps)
    }
    @Test fun sourceToggleAndNetworkChangesDuringMappingDoNotPublishMixedState() {
        for (change in 0..3) {
            val w = QuickSettingsWifiFixture(); var net: Any? = w.network; w.readNetwork = { net }
            w.transform = {
                when (change) {
                    0 -> net = w.instance("android.net.Network")
                    1 -> w.toggle.value = w.scanning
                    2 -> w.put(w.repository, "connectivityManager", w.instance("android.net.ConnectivityManager"))
                    3 -> w.put(w.source, "connectivityRepository", w.instance(w.repositoryName))
                }; w.model
            }
            assertTrue(assertThrows(ExecutionException::class.java) { read(w) }.cause is CapabilityUnavailable)
        }
    }
    @Test fun platformAndOriginalTransformFailuresArePreserved() {
        for (location in 0..2) {
            val w = QuickSettingsWifiFixture(); val error = SecurityException("failure:$location")
            when (location) { 0 -> w.readNetwork = { throw error }; 1 -> w.readCaps = { throw error }; 2 -> w.transform = { throw error } }
            val actual = assertThrows(ExecutionException::class.java) { read(w) }.cause!!
            assertEquals(error.javaClass, actual.javaClass); assertEquals(error.message, actual.message)
            if (actual !== error) { assertSame(error, actual.cause); assertTrue(actual.stackTrace.any { it.className.startsWith("_COROUTINE.") }) }
        }
    }
    @Test fun cancelledBlockedReadKeepsForeignOwnerUntilThePlatformActuallyReturns() {
        val w = QuickSettingsWifiFixture(); val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val leases = AtomicInteger(); val executor = Executors.newSingleThreadExecutor(); val dispatcher = executor.asCoroutineDispatcher()
        val calls = QuickSettingsForeignCalls(SystemBarMembers(w.loader), { leases.incrementAndGet(); AutoCloseable { leases.decrementAndGet() } })
        w.readNetwork = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); w.network }
        try {
            val call = calls.first(dispatcher) { w.reader().flow(w.source, 10) }
            assertTrue(entered.await(5, TimeUnit.SECONDS)); call.cancel(); calls.close()
            assertEquals(1, leases.get()); assertFalse(calls.idle); assertFalse(calls.awaitClosed(1))
            release.countDown(); assertTrue(calls.awaitClosed(2000)); assertEquals(0, leases.get())
            assertTrue(call.result.isCompletedExceptionally)
        } finally { release.countDown(); calls.close(); calls.awaitClosed(2000); dispatcher.close(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS)) }
    }
}
