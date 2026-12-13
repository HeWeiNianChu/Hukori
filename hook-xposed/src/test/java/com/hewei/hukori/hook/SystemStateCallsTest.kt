package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.RunToken
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class SystemStateCallsTest {
    class Night {
        var schedule = "AUTO"; var active = false; var accepted = true; var calls = 0
        fun setNightModeActivated(value: Boolean): Boolean { calls++; if(accepted) active = value; return accepted }
        fun setNightMode(value: Int) { error("must not replace an automatic schedule") }
    }
    @Test fun activationPreservesScheduleAndRejectedWritesAreNotRetried() {
        val target = Night(); val calls = AppearanceCall(HukoriCallTarget(target, Night::class.java))
        calls.set(true) {}; assertTrue(target.active); assertEquals("AUTO", target.schedule)
        target.accepted = false
        assertThrows(CapabilityUnavailable::class.java) { calls.set(false) {} }
        assertTrue(target.active); assertEquals(2, target.calls)
    }
    class LegacyNight {
        var mode = 0; var writes = 0
        var onRead: () -> Unit = {}
        fun getNightMode(): Int { onRead(); return mode }
        fun setNightMode(value: Int) { writes++; mode = value }
    }
    @Test fun legacyManualModeWorksButAutomaticScheduleAndCrossUserWritesArePreserved() {
        val target = LegacyNight(); val calls = AppearanceCall(HukoriCallTarget(target, LegacyNight::class.java))
        assertThrows(CapabilityUnavailable::class.java) { calls.set(true) {} }; assertEquals(0, target.writes)
        target.mode = 1; calls.set(true) {}; assertEquals(2, target.mode)
        val other = AppearanceCall(HukoriCallTarget(target, LegacyNight::class.java), 10)
        assertThrows(CapabilityUnavailable::class.java) { other.set(false) {} }; assertEquals(1, target.writes)
    }
    @Test fun cancellationDuringLegacyModeReadPreventsWrite() {
        val token = RunToken()
        val target = LegacyNight().apply { mode = 1; onRead = { token.cancelled = true } }
        val calls = AppearanceCall(HukoriCallTarget(target, LegacyNight::class.java))
        assertThrows(CancellationException::class.java) { calls.set(true, token::check) }
        assertEquals(0, target.writes)
        assertEquals(1, target.mode)
    }
    @Test fun cancelledModernActivationDoesNotSubmit() {
        val token = RunToken().apply { cancelled = true }
        val target = Night()
        val calls = AppearanceCall(HukoriCallTarget(target, Night::class.java))
        assertThrows(CancellationException::class.java) { calls.set(true, token::check) }
        assertEquals(0, target.calls)
        assertEquals("AUTO", target.schedule)
    }
    class ModernRotation {
        var frozen = false; val calls = mutableListOf<String>()
        fun freezeDisplayRotation(display: Int, angle: Int, caller: String) { calls += "$display:$angle:$caller"; frozen = true }
        fun thawDisplayRotation(display: Int, caller: String) { calls += "thaw:$display:$caller"; frozen = false }
        fun isDisplayRotationFrozen(display: Int): Boolean { check(display == 0); return frozen }
        fun freezeRotation(angle: Int) { error("preferred display contract should be used") }
    }
    class LegacyRotation {
        var angle = 99; var frozen = false
        fun freezeRotation(value: Int) { angle = value; frozen = true }
        fun thawRotation() { frozen = false }
        fun isRotationFrozen() = frozen
    }
    @Test fun modernAndLegacyRotationSupportAllModesAndCancellationBeforeWrite() {
        val modern = ModernRotation(); val calls = RotationCalls(HukoriCallTarget(modern, ModernRotation::class.java))
        calls.set("LOCK_CURRENT") {}; assertEquals("0:-1:Hukori", modern.calls.last())
        calls.set("TOGGLE") {}; assertFalse(modern.frozen)
        calls.set("TOGGLE") {}; assertTrue(modern.frozen)
        for((angle, value) in listOf("0" to 0, "90" to 1, "180" to 2, "270" to 3)) {
            calls.set(angle) {}; assertEquals("0:$value:Hukori", modern.calls.last())
        }
        val count = modern.calls.size
        assertThrows(IllegalStateException::class.java) { calls.set("AUTO") { error("cancelled") } }
        assertEquals(count, modern.calls.size)
        val old = LegacyRotation(); val legacy = RotationCalls(HukoriCallTarget(old, LegacyRotation::class.java))
        legacy.set("270") {}; assertEquals(3, old.angle)
        legacy.set("AUTO") {}; assertFalse(old.frozen)
    }
    class Recents {
        var shows = 0; var visible = false
        fun showRecentApps(altTab: Boolean) { check(!altTab); shows++; visible = true }
        fun toggleRecentApps() { error("show must not toggle") }
    }
    @Test fun repeatedRecentsAlwaysShowsAndNeverToggles() {
        val host = Recents(); val calls = RecentsCall(Recents::class.java)
        repeat(2) { calls.show(host) }
        assertEquals(2, host.shows); assertTrue(host.visible)
    }
    class Health {
        @JvmField var chargerAcOnline = false
        @JvmField var chargerUsbOnline = false
        @JvmField var chargerWirelessOnline = false
        @JvmField var chargerDockOnline = false
        @JvmField var batteryStatus = 4 // NOT_CHARGING, deliberately independent of plugged.
    }
    class Battery {
        @JvmField val mLock: Any = Any()
        @JvmField var mHealthInfo: Health? = Health()
    }
    @Test fun externalPowerIncludesPausedFullWirelessAndDockWithoutReadingChargeStatus() {
        val owner = Battery(); val reader = PluggedStateReader(owner, "mHealthInfo")
        assertFalse(reader.read())
        owner.mHealthInfo!!.chargerUsbOnline = true; assertTrue(reader.read())
        owner.mHealthInfo!!.batteryStatus = 5; assertTrue(reader.read())
        owner.mHealthInfo!!.chargerUsbOnline = false; owner.mHealthInfo!!.chargerWirelessOnline = true; assertTrue(reader.read())
        owner.mHealthInfo!!.chargerWirelessOnline = false; owner.mHealthInfo!!.chargerDockOnline = true; assertTrue(reader.read())
        owner.mHealthInfo = null; assertThrows(CapabilityUnavailable::class.java) { reader.read() }
    }
}
