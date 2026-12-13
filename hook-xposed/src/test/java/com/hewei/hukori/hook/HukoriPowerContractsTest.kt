package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test

class HukoriPowerContractsTest {
    private fun target(value: Any) = HukoriCallTarget(value, value.javaClass)
    class WakeOnly {
        var calls = 0; var args = emptyList<Any>(); var fail = false
        fun wakeUp(time: Long, reason: Int, detail: String, pkg: String) {
            calls++; args = listOf(time, reason, detail, pkg)
            if (fail) error("submitted-then-transport-lost")
        }
    }
    class SleepOnly {
        var calls = 0; var args = emptyList<Any>()
        fun goToSleep(time: Long, reason: Int, flags: Int) { calls++; args = listOf(time, reason, flags) }
    }
    class Manager {
        var wakes = 0; var sleeps = 0
        fun wakeUp(time: Long, reason: Int, tag: String) { assertEquals(2, reason); assertEquals("Hukori:automation", tag); wakes++ }
        fun goToSleep(time: Long) { sleeps++ }
    }
    @Test fun operationsArePreparedIndependentlyAndNeverChangeDefaultGroupScope() {
        val wake = WakeOnly(); val sleep = SleepOnly()
        val a = HukoriPowerMethods({ target(wake) }, { error("unused power manager") }, "fixture.op")
        val b = HukoriPowerMethods({ target(sleep) }, { error("unused power manager") }, "fixture.op")
        val preparedWake = a.wake; val preparedSleep = b.sleep
        assertEquals(0, wake.calls); assertEquals(0, sleep.calls)
        repeat(20) { preparedWake.time(it.toLong()); preparedSleep.time(it.toLong()) }
        assertEquals(listOf(19L, 2, "Hukori:automation", "fixture.op"), wake.args)
        assertEquals(listOf<Any>(19L, 0, 0), sleep.args)
        assertEquals(20, wake.calls); assertEquals(20, sleep.calls)
    }
    @Test fun equivalentManagerFallbackIsSelectedBeforeExecutionAndUnknownWritesNeverRetry() {
        val manager = Manager(); val raw = WakeOnly()
        val direct = HukoriPowerMethods({ target(raw) }, { target(manager) }, "android")
        raw.fail = true
        assertEquals("submitted-then-transport-lost", assertThrows(IllegalStateException::class.java) { direct.wake.time(1) }.message)
        assertEquals(1, raw.calls); assertEquals(0, manager.wakes)
        val fallback = HukoriPowerMethods({ target(Any()) }, { target(manager) }, "android")
        val wake = fallback.wake; val sleep = fallback.sleep
        assertEquals(0, manager.wakes); assertEquals(0, manager.sleeps)
        wake.time(2); sleep.time(3)
        assertEquals(1, manager.wakes); assertEquals(1, manager.sleeps)
    }
    open class UserManager { fun isDeviceLocked(user: Int) = false }
    class DeviceManager : UserManager() { fun isDeviceLocked(user: Int, device: Int) = false }
    class Scope {
        var device = 41; var display = 7
        fun getDeviceId() = device
        fun getAssociatedDisplayId() = display
    }
    class OneTrust {
        var selected = -1; var calls = 0; var fail = false
        fun isDeviceLocked(user: Int): Boolean { selected = user; calls++; if (fail) error("trust-unavailable"); return false }
    }
    open class TwoTrust {
        var selected = -1; var second = -1; var calls = 0; var fail = false
        fun isDeviceLocked(user: Int, other: Int): Boolean { selected = user; second = other; calls++; if (fail) error("trust-unavailable"); return true }
    }
    class AmbiguousTrust : TwoTrust() { fun isDeviceLocked(user: Int) = false }
    @Test fun sameTwoIntSignatureUsesTheActualCallerMeaningAndCurrentContextIdentity() {
        val scope = Scope(); val old = OneTrust(); val display = TwoTrust(); val device = TwoTrust()
        val single = HukoriDeviceLockMethods(target(old), UserManager::class.java, target(Any()), 10)
        val associated = HukoriDeviceLockMethods(target(display), UserManager::class.java, target(scope), 11)
        val virtual = HukoriDeviceLockMethods(target(device), DeviceManager::class.java, target(scope), 12)
        assertEquals(HukoriDeviceLockMethods.Profile.USER, single.profile)
        assertFalse(single.locked()); assertEquals(10, old.selected)
        assertEquals(HukoriDeviceLockMethods.Profile.ASSOCIATED_DISPLAY, associated.profile)
        assertTrue(associated.locked()); assertEquals(11, display.selected); assertEquals(7, display.second)
        assertEquals(HukoriDeviceLockMethods.Profile.DEVICE, virtual.profile)
        assertTrue(virtual.locked()); assertEquals(12, device.selected); assertEquals(41, device.second)
        scope.device = 42; scope.display = 8
        virtual.locked(); associated.locked()
        assertEquals(42, device.second); assertEquals(8, display.second)
    }
    @Test fun falseIsRealFalseAndMissingAmbiguousOrFailedTrustNeverBecomesFalse() {
        val trust = OneTrust()
        val single = HukoriDeviceLockMethods(target(trust), UserManager::class.java, target(Any()), 10)
        assertFalse(single.locked()); assertEquals(1, trust.calls)
        trust.fail = true
        assertEquals("trust-unavailable", assertThrows(IllegalStateException::class.java) { single.locked() }.message)
        assertEquals(2, trust.calls)
        assertThrows(CapabilityUnavailable::class.java) { HukoriDeviceLockMethods(target(AmbiguousTrust()), UserManager::class.java, target(Scope()), 0) }
        assertThrows(CapabilityUnavailable::class.java) { HukoriDeviceLockMethods(target(TwoTrust()), DeviceManager::class.java, target(Any()), 0) }
        assertThrows(CapabilityUnavailable::class.java) { HukoriDeviceLockMethods(target(OneTrust()), DeviceManager::class.java, target(Scope()), 0) }
    }
}
