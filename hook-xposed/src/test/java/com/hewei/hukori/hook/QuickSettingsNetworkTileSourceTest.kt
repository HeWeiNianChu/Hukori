package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class QuickSettingsNetworkTileSourceTest {
    private fun read(w: QuickSettingsNetworkFixture, mobile: Boolean = false): Int {
        val calls = QuickSettingsForeignCalls(SystemBarMembers(w.loader), w::retain)
        try {
            return calls.first(Dispatchers.Unconfined) { w.reader().flow(if (mobile) requireNotNull(w.mobile) else w.internet, 10) }
                .result.get(3, TimeUnit.SECONDS) as Int
        } finally { calls.close(); assertTrue(calls.awaitClosed(2000)); assertEquals(0, w.leases.get()) }
    }
    private fun rejected(w: QuickSettingsNetworkFixture, mobile: Boolean = false) =
        assertThrows(ExecutionException::class.java) { read(w, mobile) }.cause!!

    @Test fun realNetworkWaitsForOriginalStartupThenUsesTheExistingTrackerMapper() {
        val w = QuickSettingsNetworkFixture(); w.defaults(wifi = true)
        val original = w.tracker; w.put(w.wifi, "wifiPickerTracker", null)
        val calls = QuickSettingsForeignCalls(SystemBarMembers(w.loader), w::retain)
        val main = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                val previous = w.inMain; w.inMain = true
                try {
                    if (w.get(w.wifi, "wifiPickerTracker") == null) {
                        w.put(w.wifi, "wifiPickerTracker", original); w.startupStates.value = "STARTED"
                    }
                    block.run()
                } finally { w.inMain = previous }
            }
        }
        val startup = QuickSettingsWifiTrackerStartup(SystemBarMembers(w.loader), calls, main)
        try {
            val value = calls.first(Dispatchers.Unconfined) { w.reader { startup }.flow(w.internet, 10) }.result.get(3, TimeUnit.SECONDS)
            assertEquals(2, value); assertTrue(w.mappings > 0)
            assertSame(original, w.get(w.wifi, "wifiPickerTracker"))
            assertEquals(0, w.startupInfo.subscriptionCount.value); assertEquals(0, w.startupStates.subscriptionCount.value)
        } finally { calls.close(); assertTrue(calls.awaitClosed(2000)); assertEquals(0, w.leases.get()) }
    }
    @Test fun demoInternetUsesCanonicalModelsWithoutLiveWifiOrTrackerReads() {
        val w = QuickSettingsNetworkFixture(includeTracker = false); w.defaults(wifi = true); w.enableDemo()
        w.put(w.wifi, "wifiManager", null)
        w.sub = { error("Demo Wi-Fi Internet ignores phone") }; w.data = { error("Demo Wi-Fi Internet ignores data") }
        try {
            for (model in listOf(w.active, w.inactive, w.invalid, w.carrier)) {
                w.demoNetwork.value = model
                assertEquals(if (model === w.active) 2 else 1, read(w))
            }
            assertEquals(0, w.mappings); assertTrue(w.demoJob!!.isActive)
        } finally { w.demoJob?.cancel() }
    }
    @Test fun demoCarrierKeepsSubscriptionDefaultAndAirplanePrecedence() {
        for (mode in 0..3) for (enabled in listOf(false, true)) {
            val w = QuickSettingsNetworkFixture(includeTracker = false); w.enableDemo(w.carrier, enabled)
            w.put(w.wifi, "wifiManager", null)
            w.defaults(wifi = mode == 0, carrier = mode == 1, mobile = mode >= 2)
            w.airplane = { if (mode == 2) 1 else 0 }
            w.data = { if (mode != 3) error("Selected demo carrier does not require data") else intArrayOf(5, if (enabled) 0 else 1) }
            try {
                assertEquals(if (if (mode == 3) !enabled else enabled) 2 else 1, read(w, mobile = true))
                assertEquals(if (mode == 3) 2 else 0, w.dataReads); assertEquals(0, w.mappings)
            } finally { w.demoJob?.cancel() }
        }
    }
    @Test fun demoOrdinaryAndUnrelatedCarrierStillUseRealDataSubscription() {
        val w = QuickSettingsNetworkFixture(includeTracker = false); w.enableDemo(w.active)
        w.data = { intArrayOf(5, 0) }; w.base.readNetwork = { error("Ordinary data ignores defaults") }
        w.put(w.wifi, "wifiManager", null)
        try {
            assertEquals(1, read(w, mobile = true))
            w.demoNetwork.value = w.carrier; w.put(w.carrier, "subscriptionId", 7)
            assertEquals(1, read(w, mobile = true)); assertEquals(0, w.base.boundReads)
        } finally { w.demoJob?.cancel() }
    }
    @Test fun demoReadRejectsModeControllerRepositoryJobAndValueChangesAtFinalBoundary() {
        for (change in 0..5) {
            val w = QuickSettingsNetworkFixture(includeTracker = false); w.defaults(wifi = true); w.enableDemo()
            w.beforeMain = { call -> if (call == 4) when (change) {
                0 -> w.put(w.demo, "isInDemoMode", false)
                1 -> w.put(w.switcher, "demoModeController", w.instance("com.android.systemui.demomode.DemoModeController"))
                2 -> w.put(w.switcher, "demoImpl", null)
                3 -> w.demoJob!!.cancel()
                4 -> w.demoNetwork.value = w.inactive
                5 -> w.currentUser = 11
            } }
            try {
                val failure = rejected(w)
                // The injected user validator deliberately throws check's original exception.
                val expected = if (change == 5) IllegalStateException::class.java else CapabilityUnavailable::class.java
                assertEquals("change=$change", expected, failure.javaClass)
            } finally { w.demoJob?.cancel() }
        }
    }
    @Test fun noSubscriptionAndWiredBranchesDoNotRequireDemoInitialization() {
        val w = QuickSettingsNetworkFixture(); w.put(w.demo, "isInDemoMode", true)
        w.sub = { -1 }; w.data = { error("Not needed") }
        assertEquals(0, read(w, mobile = true))
        w.defaults(ethernet = true, wifi = true); assertEquals(2, read(w))
    }
    @Test fun internetEthernetAndDisconnectedDoNotRequireAnyPhoneOrWifiLayout() {
        val w = QuickSettingsNetworkFixture(includeMobile = false)
        w.sub = { error("No phone source is needed") }; w.data = { error("No data source is needed") }
        w.defaults(ethernet = true, mobile = true, wifi = true, carrier = true)
        assertEquals(2, read(w)) // Ethernet wins; validation is irrelevant to activation.
        w.defaults(); w.base.readNetwork = { null }
        assertEquals(1, read(w)); assertEquals(0, w.subReads); assertEquals(0, w.dataReads)
        assertEquals(2, w.base.maps); assertEquals(4, w.base.networkReads)
    }
    @Test fun internetMobileAndCarrierNeedOnlyTheActiveSubscription() {
        val w = QuickSettingsNetworkFixture(includeWifi = false)
        w.data = { error("Internet activation does not depend on data enabled or initialized") }
        for (carrier in listOf(false, true)) {
            w.defaults(mobile = !carrier, carrier = carrier)
            w.sub = { 5 }; assertEquals(2, read(w))
            w.sub = { -1 }; assertEquals(1, read(w))
        }
        assertEquals(0, w.dataReads); assertEquals(8, w.subReads)
    }
    @Test fun mobileWithoutActiveSubscriptionDoesNotRequireNetworkWifiOrDataState() {
        val w = QuickSettingsNetworkFixture(includeWifi = false)
        w.sub = { -1 }; w.data = { error("No subscription") }; w.base.readNetwork = { error("No default-network dependency") }
        assertEquals(0, read(w, mobile = true)); assertEquals(0, w.base.boundReads); assertEquals(0, w.dataReads)
    }
    @Test fun ordinaryMobileDataDoesNotNeedTrackerOrDefaultNetwork() {
        val w = QuickSettingsNetworkFixture(includeTracker = false)
        w.base.readNetwork = { error("Ordinary mobile data ignores the default network") }
        w.put(w.manager, "network", null)
        for (enabled in 0..1) { w.data = { intArrayOf(5, enabled) }; assertEquals(enabled + 1, read(w, mobile = true)) }
        assertEquals(0, w.base.boundReads); assertEquals(0, w.mappings); assertEquals(4, w.dataReads)
    }
    @Test fun carrierMergedUsesWifiOnlyWhenOriginalModelSubAndSelectionAgree() {
        for (mode in 0..3) for (enabled in listOf(false, true)) {
            val w = QuickSettingsNetworkFixture(); w.put(w.info, "merged", true); w.put(w.info, "sub", 5)
            w.mapping = { w.carrier }; w.put(w.manager, "state", if (enabled) 3 else 1)
            w.defaults(wifi = mode == 0, carrier = mode == 1, mobile = mode >= 2)
            w.airplane = { if (mode == 2) 1 else 0 }
            w.data = { if (mode != 3) error("Carrier-selected state must not require data settings") else intArrayOf(5, if (enabled) 0 else 1) }
            assertEquals(if (if (mode == 3) !enabled else enabled) 2 else 1, read(w, mobile = true))
            assertEquals(if (mode >= 2) 1 else 0, w.airplaneReads)
            assertEquals(if (mode == 3) 2 else 0, w.dataReads); assertEquals(1, w.mappings)
        }
    }
    @Test fun unrelatedCarrierAndOriginalInvalidModelUseOrdinaryPhoneData() {
        val w = QuickSettingsNetworkFixture(); w.put(w.info, "merged", true); w.put(w.info, "sub", 7)
        w.data = { intArrayOf(5, 0) }; w.base.readNetwork = { error("This branch does not need default connectivity") }
        assertEquals(1, read(w, mobile = true)); assertEquals(0, w.mappings)
        w.put(w.info, "sub", 5); w.mapping = { w.invalid }
        assertEquals(1, read(w, mobile = true)); assertEquals(1, w.mappings); assertEquals(0, w.base.boundReads)
    }
    @Test fun internetWifiKeepsOriginalActiveInvalidAndInactiveModels() {
        val w = QuickSettingsNetworkFixture(); w.defaults(wifi = true)
        w.data = { error("Wi-Fi Internet does not read phone data") }; w.sub = { error("Wi-Fi Internet does not read active subscription") }
        w.mapping = { w.active }; assertEquals(2, read(w))
        w.put(w.info, "rssi", -127); w.mapping = { w.active }; assertEquals(2, read(w)) // Original history can remain valid.
        w.mapping = { w.invalid }; assertEquals(1, read(w))
        w.put(w.manager, "network", null); w.put(w.tracker, "mConnectedWifiEntry", null)
        assertEquals(1, read(w)); assertEquals(0, w.subReads); assertEquals(0, w.dataReads)
    }
    @Test fun staleTrackerNetworkAndImpossiblePrimaryModelNeverBecomeInactiveOrActive() {
        val w = QuickSettingsNetworkFixture(); w.defaults(wifi = true)
        w.put(w.entry, "mNetwork", w.instance("android.net.Network"))
        assertTrue(rejected(w) is CapabilityUnavailable)
        w.put(w.entry, "mNetwork", w.base.network); w.put(w.info, "primary", false)
        assertTrue(rejected(w) is CapabilityUnavailable)
        w.put(w.info, "primary", true); w.put(w.tracker, "mConnectedWifiEntry", null)
        assertTrue(rejected(w) is CapabilityUnavailable)
    }
    @Test fun sourceChangesAtTheOriginalMapperOrFinalMainBarrierAreRejected() {
        for (change in 0..6) {
            val w = QuickSettingsNetworkFixture(); w.defaults(wifi = true)
            w.mapping = {
                when (change) {
                    0 -> w.registered = emptyList()
                    1 -> w.put(w.internet, "connectivityRepository", w.instance(w.base.repositoryName))
                    2 -> w.put(w.switcher, "realImpl", w.instance(w.wifiName))
                    3 -> w.put(w.picker, "applicationContext", w.instance("android.content.Context"))
                    4 -> w.currentUser = 11
                    5 -> w.put(w.demo, "isInDemoMode", true)
                    6 -> w.put(w.wifi, "wifiPickerTracker", null)
                }; w.active
            }
            val failure = rejected(w)
            assertTrue("change=$change $failure", failure is CapabilityUnavailable || failure is IllegalStateException)
        }
    }
    @Test fun applicationContextAndPerUserTrackerContextsHaveDifferentContracts() {
        val app = QuickSettingsNetworkFixture(); app.defaults(wifi = true)
        assertEquals(0, app.get(app.context, "user")); assertEquals(2, read(app))
        val perUser = QuickSettingsNetworkFixture(perUser = true); perUser.defaults(wifi = true)
        assertEquals(2, read(perUser)); perUser.put(perUser.context, "user", 11)
        assertTrue(rejected(perUser) is CapabilityUnavailable)
    }
    @Test fun demoUnknownAndChangedPhoneValuesAreNotSubstitutedWithRealOrDisabledState() {
        val w = QuickSettingsNetworkFixture(); w.defaults(wifi = true); w.put(w.demo, "isInDemoMode", true)
        assertTrue(rejected(w) is CapabilityUnavailable)
        w.put(w.demo, "isInDemoMode", false); w.put(w.manager, "network", null)
        w.data = { intArrayOf(6, 1) }; assertTrue(rejected(w, true) is CapabilityUnavailable)
        w.data = { intArrayOf(5, -1) }; assertTrue(rejected(w, true) is CapabilityUnavailable)
        w.data = { intArrayOf(5, 1) }; var reads = 0; w.sub = { if (++reads == 1) 5 else 6 }
        assertTrue(rejected(w, true) is CapabilityUnavailable)
    }
    @Test fun originalExceptionsArePreservedAndGenerationIsReleased() {
        val w = QuickSettingsNetworkFixture(); w.defaults(wifi = true)
        val failure = SecurityException("original mapping denied")
        w.mapping = { throw failure }
        val actual = rejected(w)
        assertEquals(failure.javaClass, actual.javaClass); assertEquals(failure.message, actual.message)
    }
    @Test fun cancellationKeepsNestedTrackerAndForeignLeasesUntilBlockedMapperReallyExits() {
        val w = QuickSettingsNetworkFixture(); w.defaults(wifi = true)
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor(); val dispatcher = executor.asCoroutineDispatcher()
        val calls = QuickSettingsForeignCalls(SystemBarMembers(w.loader), w::retain)
        try {
            w.mapping = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); w.active }
            val call = calls.first(dispatcher) { w.reader().flow(w.internet, 10) }
            assertTrue(entered.await(2, TimeUnit.SECONDS)); call.cancel(); calls.close()
            assertFalse(calls.idle); assertEquals(2, w.leases.get()); assertFalse(calls.awaitClosed(1))
            release.countDown(); assertTrue(calls.awaitClosed(2000)); assertEquals(0, w.leases.get())
            assertTrue(call.result.isCompletedExceptionally)
        } finally { release.countDown(); calls.close(); calls.awaitClosed(2000); dispatcher.close(); assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS)) }
    }
}
