package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test

class RawTouchFormatTest {
    @Test fun realDeviceSentinelDoesNotBecomeZeroIdleOrUseCookedTimeAsRaw() {
        val text=requireNotNull(javaClass.getResourceAsStream("/screen-touch/gm1910-empty-raw-time.txt")).bufferedReader().use { it.readText() }
        val records=RawTouchSnapshot.parse(text)
        assertEquals(listOf(RawTouchSnapshot.Record(3,0,Long.MIN_VALUE)),records)
        assertThrows(CapabilityUnavailable::class.java) { RawTouchSnapshot.idleMillis(records,setOf(0),1_000_000) }
    }
    @Test fun diagnosticTextAndRecordBudgetsAreEnforced() {
        assertThrows(CapabilityUnavailable::class.java) { RawTouchSnapshot.parse(" ".repeat(4*1024*1024+1)) }
        val text=buildString {
            append("Input Reader State:\n")
            repeat(257) { id -> append("  Device $id:\n    Sources: TOUCHSCREEN\n    Viewport: displayId=0\n    Last Raw Touch:\n      When: 1000000\n") }
        }
        assertThrows(CapabilityUnavailable::class.java) { RawTouchSnapshot.parse(text) }
    }
}
