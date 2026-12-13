package com.hewei.hukori.hook

import android.media.AudioDeviceInfo
import android.net.NetworkInfo
import android.nfc.NfcAdapter
import android.telephony.TelephonyManager
import com.hewei.hukori.model.DeviceAppControls as D
import com.hewei.hukori.model.ScriptNode
import com.hewei.hukori.model.SystemControls
import com.hewei.hukori.runtime.CapabilityUnavailable
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class DeviceSignalControlsTest {
    @Suppress("DEPRECATION")
    @Test fun initialVpnIdleIsDisconnectedWithoutTreatingOtherUnknownStatesAsDisconnected() {
        assertFalse(DeviceSignalValues.vpnConnected(NetworkInfo.State.UNKNOWN, NetworkInfo.DetailedState.IDLE))
        for (detailedState in NetworkInfo.DetailedState.values().filter { it != NetworkInfo.DetailedState.IDLE } + null) {
            assertThrows(CapabilityUnavailable::class.java) {
                DeviceSignalValues.vpnConnected(NetworkInfo.State.UNKNOWN, detailedState)
            }
        }
        for (detailedState in NetworkInfo.DetailedState.values().toList() + null) {
            assertThrows(CapabilityUnavailable::class.java) {
                DeviceSignalValues.vpnConnected(null, detailedState)
            }
        }
        assertTrue(DeviceSignalValues.vpnConnected(NetworkInfo.State.CONNECTED, NetworkInfo.DetailedState.CONNECTED))
        val disconnected = mapOf(
            NetworkInfo.State.CONNECTING to NetworkInfo.DetailedState.CONNECTING,
            NetworkInfo.State.DISCONNECTING to NetworkInfo.DetailedState.DISCONNECTING,
            NetworkInfo.State.DISCONNECTED to NetworkInfo.DetailedState.DISCONNECTED,
            NetworkInfo.State.SUSPENDED to NetworkInfo.DetailedState.SUSPENDED,
        )
        for ((state, detailedState) in disconnected) {
            assertFalse(DeviceSignalValues.vpnConnected(state, detailedState))
        }
    }

    @Test fun nfcTransitionsAndUnknownSlotsPropagateAsUnavailable() {
        assertTrue(DeviceSignalValues.nfcEnabled(NfcAdapter.STATE_ON))
        assertFalse(DeviceSignalValues.nfcEnabled(NfcAdapter.STATE_OFF))
        for (state in listOf(NfcAdapter.STATE_TURNING_ON, NfcAdapter.STATE_TURNING_OFF, -1)) {
            assertThrows(CapabilityUnavailable::class.java) { DeviceSignalValues.nfcEnabled(state) }
        }
        val idle = TelephonyManager.CALL_STATE_IDLE
        val active = TelephonyManager.CALL_STATE_OFFHOOK
        val ringing = TelephonyManager.CALL_STATE_RINGING
        assertTrue(DeviceSignalValues.ringing(intArrayOf(active, ringing)))
        assertTrue(DeviceSignalValues.ringing(intArrayOf(ringing, -1)))
        assertFalse(DeviceSignalValues.ringing(intArrayOf(idle, active)))
        assertThrows(CapabilityUnavailable::class.java) { DeviceSignalValues.ringing(intArrayOf(idle, -1)) }
        assertThrows(CapabilityUnavailable::class.java) { DeviceSignalValues.ringing(intArrayOf()) }
    }

    @Test fun onlyHeadphoneOutputsCountAsWiredHeadsets() {
        assertEquals(1, DeviceSignalValues.headsetKind(AudioDeviceInfo.TYPE_WIRED_HEADSET))
        assertEquals(1, DeviceSignalValues.headsetKind(AudioDeviceInfo.TYPE_WIRED_HEADPHONES))
        assertEquals(2, DeviceSignalValues.headsetKind(AudioDeviceInfo.TYPE_USB_HEADSET))
        for (type in listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)) {
            assertEquals(0, DeviceSignalValues.headsetKind(type))
        }
    }

    @Test fun rssiThresholdsAreFixedAndComparisonsRespectDisconnection() {
        val levels = mapOf(-126 to 0, -100 to 0, -89 to 0, -88 to 1, -78 to 1, -77 to 2,
            -67 to 2, -66 to 3, -56 to 3, -55 to 4, 0 to 4)
        levels.forEach { (rssi, level) -> DeviceSignalValues.requireRssi(rssi); assertEquals(level, DeviceSignalValues.fixedLevel(rssi)) }
        for (invalid in listOf(-127, -200, 1)) assertThrows(CapabilityUnavailable::class.java) { DeviceSignalValues.requireRssi(invalid) }
        val comparisons = mapOf("GE" to true, "GT" to false, "EQ" to true, "NE" to false, "LT" to false, "LE" to true)
        for (unit in listOf("LEVEL", "DBM")) for ((op, expected) in comparisons) {
            val values = mapOf("unit" to unit, "compare" to op, "level" to "2", "dbm" to "-70").mapValues { JsonPrimitive(it.value) }
            val plan = SystemControls.parse(ScriptNode(provider = D.WIFI, configuration = values))
            assertEquals(expected, DeviceSignalValues.matchesWifi(plan, -70))
            assertFalse(DeviceSignalValues.matchesWifi(plan, null))
        }
    }

    @Test fun incompleteRecentsOnlyProvePositiveMembershipAndVisibleForeignActivitiesProtectTheCard() {
        val card = ApplicationTaskAccess.Card(7, "com.example.base")
        val other = card.copy(id = 8)
        val partial = ApplicationTaskAccess.Cards(listOf(card, other), false)
        assertTrue(partial.contains(card.packageName))
        assertThrows(CapabilityUnavailable::class.java) { partial.contains("com.example.missing") }
        assertFalse(partial.copy(complete = true).contains("com.example.missing"))
        val visible = ApplicationActivityAccess.VisibleTargets(setOf("com.example.foreground"), setOf(7))
        assertTrue(visible.contains(card))
        assertTrue(visible.contains(other.copy(packageName = "com.example.foreground")))
        assertFalse(visible.contains(other))
    }
    @Test fun vpnApplicationMatchKeepsUnknownDistinctFromAnotherAppOrLegacyVpn() {
        assertTrue(DeviceSignalValues.vpnApplication(true, null, "", null))
        assertFalse(DeviceSignalValues.vpnApplication(false, null, "com.example.a", null))
        assertTrue(DeviceSignalValues.vpnApplication(true, "com.example.a", "com.example.a", null))
        assertFalse(DeviceSignalValues.vpnApplication(true, "com.example.b", "com.example.a", null))
        assertFalse(DeviceSignalValues.vpnApplication(true, "[Legacy VPN]", "com.example.a", "[Legacy VPN]"))
        assertThrows(CapabilityUnavailable::class.java) {
            DeviceSignalValues.vpnApplication(true, null, "com.example.a", null)
        }
        assertThrows(CapabilityUnavailable::class.java) {
            DeviceSignalValues.vpnApplication(true, "?", "com.example.a", null)
        }
    }

}
