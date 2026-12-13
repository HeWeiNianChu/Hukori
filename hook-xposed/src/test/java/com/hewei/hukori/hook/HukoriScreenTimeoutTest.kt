package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class HukoriScreenTimeoutTest {
    private fun plan(id: String, vararg values: Pair<String, String>) = SystemControls.parse(ScriptNode(provider = id,
        configuration = values.associate { it.first to JsonPrimitive(it.second) }))
    private class Port : HukoriDisplayPort {
        var stored = 30001; var writes = 0; var reads = 0; var denied = false; var missing = false
        override fun prepareBrightness(read: Boolean, write: Boolean) = error("timeout must not prepare brightness")
        override fun brightness(): Double = error("unrelated")
        override fun brightness(value: Double) = error("unrelated")
        override fun setting(key: String): Int { assertEquals("screen_off_timeout", key); reads++; if (missing) error("missing-setting"); return stored }
        override fun setting(key: String, value: Int) { assertEquals("screen_off_timeout", key); writes++; if (denied) error("write-denied"); stored = value }
    }
    @Test fun boundsAreValidatedAndExplicitWritesDoNotReadOrPrepareBrightness() {
        val p = Port(); val controls = DisplayControls(p)
        for (value in listOf("0", "-1", "2147484", "1.5")) assertThrows(IllegalArgumentException::class.java) { plan(SystemControls.TIMEOUT, "seconds" to value) }
        controls.execute(plan(SystemControls.TIMEOUT, "seconds" to "1"), RunToken()); assertEquals(1000, p.stored)
        controls.execute(plan(SystemControls.TIMEOUT, "seconds" to "2147483"), RunToken()); assertEquals(2147483000, p.stored)
        assertEquals(2, p.writes); assertEquals(0, p.reads)
        p.denied = true
        assertEquals("write-denied", assertThrows(IllegalStateException::class.java) { controls.execute(plan(SystemControls.TIMEOUT), RunToken()) }.message)
        assertEquals(3, p.writes)
    }
    @Test fun allComparisonsPreserveMillisecondFractionsAndInvalidStateIsNotFalse() {
        val p = Port(); val controls = DisplayControls(p)
        for ((compare, expected) in mapOf("GE" to true, "GT" to true, "EQ" to false, "NE" to true, "LE" to false, "LT" to false)) {
            val plan = plan(SystemControls.TIMEOUT_MATCH, "compare" to compare, "seconds" to "30")
            val value = controls.read(plan, RunToken()); assertEquals(30.001, value as Double, 0.0)
            assertEquals(expected, controls.matches(plan, value))
        }
        p.stored = -1
        assertThrows(CapabilityUnavailable::class.java) { controls.read(plan(SystemControls.TIMEOUT_MATCH), RunToken()) }
        p.missing = true
        assertEquals("missing-setting", assertThrows(IllegalStateException::class.java) { controls.read(plan(SystemControls.TIMEOUT_MATCH), RunToken()) }.message)
    }
}
