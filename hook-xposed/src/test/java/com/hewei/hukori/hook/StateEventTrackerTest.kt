package com.hewei.hukori.hook

import com.hewei.hukori.model.StateTriggers as S
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StateEventTrackerTest {
    private val events = ArrayList<Pair<String, Map<String, JsonElement>>>()
    private val tracker = StateEventTracker { id, values -> events += id to values }.apply { select(S.ids) }
    private fun enabled() = events.map { it.second.getValue("enabled").jsonPrimitive.boolean }
    @Test fun baselineDuplicatesUnknownAndRemovalDoNotRunRules() {
        tracker.seedSwitch(S.WIFI, false)
        tracker.change(S.WIFI, null); tracker.change(S.WIFI, false); assertTrue(events.isEmpty())
        tracker.change(S.WIFI, true); tracker.change(S.WIFI, true); tracker.change(S.WIFI, false)
        assertEquals(listOf(true, false), enabled())
        tracker.select(emptySet()); tracker.change(S.WIFI, true); assertEquals(2, events.size)
        tracker.select(setOf(S.WIFI)); tracker.seedSwitch(S.WIFI, false); tracker.change(S.WIFI, false)
        assertEquals(2, events.size)
    }
    @Test fun allBooleanSourcesUseTransitionsNotRepeatedValues() {
        (S.ids - S.WIFI_SIGNAL).forEach { id -> tracker.seedSwitch(id, false); tracker.change(id, true); tracker.change(id, true); tracker.change(id, false) }
        assertEquals((S.ids.size - 1) * 2, events.size)
    }
    @Test fun switchHintRepresentsAnActualCommittedChangeBeforeBaselineRead() {
        tracker.change(S.AIRPLANE, true, previous = false)
        tracker.seedSwitch(S.AIRPLANE, false)
        tracker.change(S.AIRPLANE, true)
        assertEquals(listOf(true), enabled())
    }
    @Test fun wifiSwitchesNetworkInOrderAndDisconnectRetainsIdentity() {
        val a = StateEventTracker.Wifi("A", "00:00:00:00:00:01")
        val b = StateEventTracker.Wifi("B", "00:00:00:00:00:02")
        tracker.seedWifi(a, 2)
        tracker.wifiConnection(true, b, true)
        tracker.wifiConnection(false, null, true)
        tracker.wifiConnection(false, null, false)
        assertEquals(listOf(false, true, false), enabled())
        assertEquals(listOf("A", "B", "B"), events.map { it.second.getValue("ssid").jsonPrimitive.content })
        assertEquals(b.bssid, events.last().second["bssid"]!!.jsonPrimitive.content)
    }
    @Test fun signalOnlyChangesWithLevelAndDoesNotFireWhileDisconnected() {
        val a = StateEventTracker.Wifi("A", "00:00:00:00:00:01")
        tracker.seedWifi(a, 2)
        tracker.wifiSignal(a, -70, 2); tracker.wifiSignal(a, -69, 2)
        tracker.wifiSignal(a, -60, 3); tracker.wifiSignal(a, -59, 3)
        assertEquals(1, events.size); assertEquals(JsonPrimitive(2), events[0].second["oldLevel"])
        assertEquals(JsonPrimitive(-60), events[0].second["rssi"])
        tracker.wifiConnection(false, null); val count = events.size
        tracker.wifiSignal(a, -50, 4); assertEquals(count, events.size)
        tracker.wifiConnection(true, a); val count2 = events.size
        tracker.wifiSignal(a, -50, 4); assertEquals(count2, events.size)
    }
    @Test fun roamingUpdatesIdentityWithoutCreatingAConnectionChange() {
        val a = StateEventTracker.Wifi("A", "00:00:00:00:00:01")
        val b = a.copy(bssid = "00:00:00:00:00:02")
        tracker.seedWifi(a, 2); tracker.wifiConnection(true, b, true)
        assertTrue(events.isEmpty())
        tracker.wifiConnection(false, null)
        assertEquals(b.bssid, events.single().second["bssid"]!!.jsonPrimitive.content)
    }
    @Test fun turningOffBluetoothDisconnectsEveryDeviceOnce() {
        val a = StateEventTracker.Device("00:00:00:00:00:01", "A")
        val b = StateEventTracker.Device("00:00:00:00:00:02", "B")
        tracker.seedBluetooth(listOf(a)); tracker.bluetoothConnection(b, true); tracker.bluetoothConnection(b, true)
        tracker.bluetoothOff(); tracker.bluetoothConnection(a, false); tracker.bluetoothConnection(b, false)
        assertEquals(listOf(true, false, false), enabled())
        assertEquals(listOf("B", "A", "B"), events.map { it.second["deviceName"]!!.jsonPrimitive.content })
    }
    @Test fun bluetoothTransportsAndMissingDisconnectNamesRetainDeviceIdentity() {
        val a = StateEventTracker.Device("00:00:00:00:00:01", "A")
        tracker.seedBluetooth(emptyList()); tracker.bluetoothConnection(a, true, 1); tracker.bluetoothConnection(a, true, 2)
        tracker.bluetoothConnection(a.copy(name = null), false, 1); assertEquals(listOf(true), enabled())
        tracker.bluetoothConnection(a.copy(name = null), false, 2)
        assertEquals(listOf(true, false), enabled()); assertEquals(JsonPrimitive("A"), events.last().second["deviceName"])
    }
    @Test fun adapterOnlySubscriptionCannotPoisonLaterConnectionBaseline() {
        tracker.select(setOf(S.BLUETOOTH)); tracker.bluetoothOff(); tracker.bluetoothOn()
        tracker.select(setOf(S.BLUETOOTH, S.BLUETOOTH_CONNECTION))
        val a = StateEventTracker.Device("00:00:00:00:00:01", "A")
        tracker.seedBluetooth(listOf(a)); tracker.bluetoothConnection(a, true)
        assertTrue(events.isEmpty())
        tracker.bluetoothOff(); assertEquals(listOf(false), enabled())
    }
    @Test fun unbondedDeviceDisconnectUsesAuthoritativeAclIdentityOnlyOnce() {
        val device = StateEventTracker.Device("00:00:00:00:00:03", "Unbonded")
        tracker.seedBluetooth(emptyList()); tracker.bluetoothConnection(device, false); tracker.bluetoothConnection(device, false)
        assertEquals(listOf(false), enabled())
        tracker.bluetoothConnection(device, true); tracker.bluetoothConnection(device, false)
        assertEquals(listOf(false, true, false), enabled())
        tracker.bluetoothOff(); tracker.bluetoothConnection(device.copy(address = "00:00:00:00:00:04"), false)
        assertEquals(3, events.size)
    }
    @Test fun torchSeedsSilentlyAggregatesCamerasAndDoesNotInventOffForUnavailable() {
        tracker.seedTorch(mapOf("0" to true, "1" to false)); assertTrue(events.isEmpty())
        tracker.torch("0", null); assertTrue(events.isEmpty())
        tracker.torch("1", true); tracker.torch("0", false); assertTrue(events.isEmpty())
        tracker.torch("1", false); tracker.torch("1", false)
        assertEquals(listOf(false), enabled())
        tracker.torch("0", true); tracker.seedTorch(mapOf("0" to false))
        tracker.torch("0", false)
        assertEquals(listOf(false, true, false), enabled())
    }
    @Test fun initialTorchHookNotificationCannotMakeAnAlreadyLitTorchLoseItsOffEdge() {
        tracker.torch("0", true); tracker.seedTorch(mapOf("0" to true)); assertTrue(events.isEmpty())
        tracker.torch("0", false); assertEquals(listOf(false), enabled())
    }
    @Test fun mobileDataTracksSubscriptionAndChangingDefaultDoesNotEmit() {
        tracker.seedData(0, 10, true, 10); tracker.seedData(1, 11, false, 10)
        tracker.defaultDataChanged(11); assertTrue(events.isEmpty())
        tracker.data(0, 10, false, true, 11); tracker.data(1, 11, true, false, 11)
        assertEquals(JsonPrimitive(false), events[0].second["defaultDataSim"])
        assertEquals(JsonPrimitive(true), events[1].second["defaultDataSim"])
        tracker.data(0, 12, true, false, 11); assertEquals(2, events.size)
    }
    @Test fun vpnFailedAfterConnectionIsOneDisconnectWhileInitialFailureIsSilent() {
        tracker.vpn(0, false, false); assertTrue(events.isEmpty())
        tracker.vpn(0, true, false); tracker.vpn(0, true, true)
        tracker.vpn(0, false, true); tracker.vpn(0, false, false)
        assertEquals(listOf(true, false), enabled())
    }
    @Test fun removingSignalSubscriptionKeepsConnectionIdentity() {
        val a = StateEventTracker.Wifi("A", null)
        tracker.seedWifi(a, 1); tracker.select(setOf(S.WIFI_CONNECTION)); tracker.wifiConnection(false, null)
        assertEquals(JsonPrimitive("A"), events.single().second["ssid"])
    }
    @Test fun vpnOwnerChangesDisconnectTheOldAppAndUnknownOwnershipCannotInventEdges() {
        tracker.vpn(0, true, false, "com.example.a")
        tracker.vpn(0, true, true, "com.example.a")
        tracker.vpn(0, true, true, "com.example.b")
        tracker.vpn(0, false, true, null, "com.example.b")
        assertEquals(listOf(true, false, true, false), enabled())
        assertEquals(listOf("com.example.a", "com.example.a", "com.example.b", "com.example.b"),
            events.map { it.second.getValue("packageName").jsonPrimitive.content })
        events.clear()
        tracker.vpn(10, true, true)
        tracker.vpn(10, true, true, "com.example.a")
        assertTrue(events.isEmpty())
        tracker.vpn(10, false, true)
        assertEquals(JsonPrimitive("com.example.a"), events.single().second["packageName"])
    }

}
