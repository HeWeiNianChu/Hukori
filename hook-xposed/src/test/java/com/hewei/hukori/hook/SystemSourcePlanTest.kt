package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class SystemSourcePlanTest {
    @Test fun methodHookBelongsToHookRegistryAndNeverToStateSourceInstaller() {
        assertTrue(SystemEventSources.requiredSources(setOf(Providers.HOOK), false).isEmpty())
        assertEquals(setOf(Providers.BROADCAST), SystemEventSources.requiredSources(setOf(Providers.HOOK), true))
        assertFalse(Providers.HOOK in SystemEventSources.requiredSources(SystemEventAvailability.ids, false))
    }
    @Test fun sharedSourcesRemainUntilTheirLastDependentIsRemoved() {
        val wifi = StateTriggers.WIFI; val bt = StateTriggers.BLUETOOTH
        assertEquals(setOf(Providers.BROADCAST), SystemEventSources.requiredSources(setOf(wifi, bt), false))
        assertEquals(setOf(Providers.BROADCAST), SystemEventSources.requiredSources(setOf(bt), false))
        assertEquals(setOf(DeviceTriggers.BATTERY_LEVEL), SystemEventSources.requiredSources(DeviceTriggers.battery, false))
        assertEquals(setOf(DeviceTriggers.BATTERY_LEVEL), SystemEventSources.requiredSources(setOf(DeviceTriggers.POWER), false))
        val direct = setOf(StateTriggers.LOCATION, StateTriggers.DND, StateTriggers.AIRPLANE)
        assertEquals(direct, SystemEventSources.requiredSources(direct, false))
        assertEquals(direct + Providers.SETTING, SystemEventSources.requiredSources(direct + Providers.SETTING, false))
        assertEquals(setOf(Providers.SETTING), SystemEventSources.requiredSources(setOf(Providers.SETTING), false))
        assertEquals(setOf(StateTriggers.WIFI_CONNECTION), SystemEventSources.requiredSources(setOf(StateTriggers.WIFI_SIGNAL), false))
        assertEquals(setOf(StateTriggers.MOBILE_DATA, Providers.BROADCAST), SystemEventSources.requiredSources(setOf(StateTriggers.MOBILE_DATA), false))
    }
    @Test fun allNativeProvidersHaveNonEmptyDependenciesWithoutInventedIds() {
        for (id in SystemEventAvailability.ids - Providers.HOOK - Providers.BROADCAST) {
            val sources = SystemEventSources.requiredSources(setOf(id), false)
            assertTrue(id, sources.isNotEmpty()); assertTrue(id, sources.all { it in Providers.triggers })
        }
    }
    @Test fun ordinaryBroadcastAndPackageAndUnlockDoNotInstallTheSendHook() {
        assertTrue(SystemEventSources.requiredSources(setOf(Providers.BROADCAST), false).isEmpty())
        assertEquals(setOf(ScreenTriggers.UNLOCK), SystemEventSources.requiredSources(setOf(ScreenTriggers.UNLOCK), false))
        assertEquals(setOf(ApplicationTriggers.PACKAGE), SystemEventSources.requiredSources(setOf(ApplicationTriggers.PACKAGE), false))
        assertEquals(setOf(Providers.BROADCAST), SystemEventSources.requiredSources(setOf(Providers.BROADCAST), true))
    }
    @Test fun broadcastLayoutsKeepDistinctUserAndSenderSlots() {
        val layouts = SystemSourceContracts.broadcasts
        assertEquals(listOf(17,18,19,20,21,21), layouts.map { it.user })
        assertEquals(listOf(14,15,16,17,18,18), layouts.map { it.uid })
        assertEquals(listOf(2,3,3,3,3,3), layouts.map { it.intent })
        for (layout in layouts) {
            assertEquals("android.content.Intent", layout.method.parameters[layout.intent])
            assertEquals("int", layout.method.parameters[layout.user]); assertEquals("int", layout.method.parameters[layout.uid])
            assertEquals("int", layout.method.result)
        }
    }
}
