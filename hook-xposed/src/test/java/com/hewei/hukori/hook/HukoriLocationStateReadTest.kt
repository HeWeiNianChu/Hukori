package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test

class HukoriLocationStateReadTest {
    class Reader {
        var enabled = false
        var calls = 0
        var denied: SecurityException? = null
        fun isLocationEnabled(): Boolean {
            calls++
            denied?.let { throw it }
            return enabled
        }
    }
    class Legacy { fun isProviderEnabled(name: String) = name.isNotEmpty() }
    class WrongResult { fun isLocationEnabled() = "enabled" }
    class WrongArguments { fun isLocationEnabled(user: Int) = user >= 0 }
    class StaticReader { companion object { @JvmStatic fun isLocationEnabled() = true } }

    @Test fun preparationHasNoReadAndBoundCallsObserveTheCurrentValue() {
        val manager = Reader()
        val read = HukoriLocationStateRead.prepare(manager)
        assertEquals(0, manager.calls)
        assertFalse(read.truth())
        manager.enabled = true
        assertTrue(read.truth())
        assertEquals(2, manager.calls)
    }

    @Test fun missingAndMismatchedContractsFailBeforeAnyRegistration() {
        listOf(Legacy(), WrongResult(), WrongArguments(), StaticReader()).forEach { manager ->
            assertThrows(CapabilityUnavailable::class.java) { HukoriLocationStateRead.prepare(manager) }
        }
    }

    @Test fun permissionFailureStaysAFailureAndDoesNotBecomeFalseOrAFallback() {
        val denied = SecurityException("owned permission failure")
        val manager = Reader().apply { this.denied = denied }
        val read = HukoriLocationStateRead.prepare(manager)
        assertSame(denied, assertThrows(SecurityException::class.java) { read.truth() })
        assertEquals(1, manager.calls)
        manager.denied = null
        manager.enabled = true
        assertTrue(read.truth())
    }
}
