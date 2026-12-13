package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class NotificationHookCallTest {
    @Test fun instrumentationFailureBeforeOrAfterOriginalCallsItOnce() {
        for (after in listOf(false, true)) {
            var calls = 0; var reported = 0
            val value = NotificationHookCall { calls++; 42 }.run({ reported++ }) {
                if (after) it.proceed()
                error("module failure")
            }
            assertEquals(42, value); assertEquals(1, calls); assertEquals(1, reported)
        }
    }
    @Test fun nativeExceptionPropagatesUnchangedAndIsNeverRetried() {
        var calls = 0; var reports = 0; val original = IllegalStateException("native")
        val actual = assertThrows(IllegalStateException::class.java) {
            NotificationHookCall { calls++; throw original }.run({ reports++ }) { it.proceed() }
        }
        assertSame(original, actual); assertEquals(1, calls); assertEquals(0, reports)
    }
    @Test fun voidMethodAndFailedDiagnosticAreAlsoCalledOnce() {
        var calls = 0
        val value = NotificationHookCall { calls++; null }.run({ error("report") }) { it.proceed(); error("module") }
        assertNull(value); assertEquals(1, calls)
    }
    @Test fun failedSyntheticPreparationDropsOnlySyntheticDelivery() {
        var calls = 0
        assertNull(NotificationHookCall { calls++; null }.run({}) { it.suppressSyntheticOnFailure(); error("unsafe replay") })
        assertEquals(0, calls)
    }
}
