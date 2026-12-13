package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class QuickSettingsDemoWifiAccessTest {
    @Test fun readsCanonicalMutableValuesWithoutStartingOrCancellingTheBorrowedJob() {
        val w = QuickSettingsNetworkFixture(); w.enableDemo()
        try {
            val reader = QuickSettingsDemoWifiAccess(SystemBarMembers(w.loader))
            for (enabled in listOf(false, true)) for (model in listOf(w.active, w.inactive, w.invalid, w.carrier)) {
                w.demoEnabled.value = enabled; w.demoNetwork.value = model
                val snapshot = reader.capture(requireNotNull(w.demoRepository))
                assertEquals(enabled, snapshot.enabled); assertSame(model, snapshot.model); snapshot.validate()
                assertTrue(w.demoJob!!.isActive)
            }
            assertEquals(0, w.mappings); assertEquals(0, w.subReads); assertEquals(0, w.dataReads)
        } finally { w.demoJob?.cancel() }
    }
    @Test fun stoppedMissingAndUnknownSourcesRemainUnavailable() {
        val w = QuickSettingsNetworkFixture(); w.enableDemo()
        val reader = QuickSettingsDemoWifiAccess(SystemBarMembers(w.loader))
        try {
            assertThrows(CapabilityUnavailable::class.java) { reader.capture(Any()) }
            w.demoNetwork.value = null
            assertThrows(CapabilityUnavailable::class.java) { reader.capture(w.demoRepository!!) }
            w.demoNetwork.value = Any()
            assertThrows(CapabilityUnavailable::class.java) { reader.capture(w.demoRepository!!) }
            w.demoNetwork.value = w.active; w.demoJob!!.cancel()
            assertThrows(CapabilityUnavailable::class.java) { reader.capture(w.demoRepository!!) }
            w.put(w.demoRepository, "demoCommandJob", null)
            assertThrows(CapabilityUnavailable::class.java) { reader.capture(w.demoRepository!!) }
        } finally { w.demoJob?.cancel() }
    }
    @Test fun capturesRejectChangedJobsBackingFlowsPublicAliasesAndValues() {
        for (change in 0..6) {
            val w = QuickSettingsNetworkFixture(); w.enableDemo()
            val replacement = Job()
            try {
                val snapshot = QuickSettingsDemoWifiAccess(SystemBarMembers(w.loader)).capture(w.demoRepository!!)
                when (change) {
                    0 -> w.put(w.demoRepository, "demoCommandJob", replacement)
                    1 -> w.demoJob!!.cancel()
                    2 -> w.put(w.demoRepository, "_wifiNetwork", MutableStateFlow(w.active))
                    3 -> w.put(w.demoRepository, "enabled", MutableStateFlow(true))
                    4 -> w.put(w.demoRepository, "network", MutableStateFlow(w.active))
                    5 -> w.demoEnabled.value = false
                    6 -> w.demoNetwork.value = w.inactive
                }
                assertThrows(CapabilityUnavailable::class.java) { snapshot.validate() }
            } finally { replacement.cancel(); w.demoJob?.cancel() }
        }
    }
}
