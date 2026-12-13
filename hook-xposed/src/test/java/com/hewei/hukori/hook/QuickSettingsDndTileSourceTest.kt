package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class QuickSettingsDndTileSourceTest {

    @Test fun manualDndUsesOneUserLabelledSnapshotAndCapturedUserDescriptionAcrossLayouts() {
        for (optimized in listOf(false, true)) {
            val w = QuickSettingsZenFixture(optimized)
            for (active in listOf(false, true)) {
                w.put(w.snapshot, "active", active)
                val value = w.read()
                assertEquals(active, w.get(value, "isActivated")); assertEquals("until 10:30", w.get(value, "extraStatus"))
                assertEquals(10, w.descriptionUser)
                if (optimized) {
                    val mode = requireNotNull(w.lastMode); val rule = requireNotNull(w.get(mode, "rule"))
                    assertEquals("MANUAL_RULE", w.get(mode, "id")); assertEquals(Instant.ofEpochSecond(123), w.get(mode, "last"))
                    assertEquals("Do not disturb", w.get(rule, "name")); assertEquals("android", w.get(rule, "pkg"))
                    assertSame(w.get(w.rule, "conditionId"), w.get(rule, "conditionId"))
                    assertSame(w.get(w.rule, "zenPolicy"), w.get(rule, "policy")); assertSame(w.get(w.rule, "zenDeviceEffects"), w.get(rule, "effects"))
                    assertEquals(0, w.get(rule, "type")); assertEquals(true, w.get(rule, "manual")); assertNull(w.get(rule, "activity"))
                    assertEquals(if (active) 13 else 2, w.get(rule, "filter"))
                }
            }
            assertEquals(2, w.reads)
            w.description = ""; assertNull(w.get(w.read(), "extraStatus"))
            w.description = null; assertNull(w.get(w.read(), "extraStatus"))
        }
    }

    @Test fun unknownOrWrongUserSnapshotsAndPlatformFailureNeverBecomeInactive() {
        for (optimized in listOf(false, true)) {
            val w = QuickSettingsZenFixture(optimized)
            w.put(w.snapshot, "user", 0)
            assertThrows(CapabilityUnavailable::class.java) { w.read() }; assertNull(w.lastMode)
            w.put(w.snapshot, "user", 10)
            w.query = { null }; assertThrows(CapabilityUnavailable::class.java) { w.read() }
            val failure = IllegalStateException("platform refused")
            w.query = { throw failure }; assertSame(failure, assertThrows(IllegalStateException::class.java) { w.read() })
            w.query = { w.snapshot }; w.put(w.userContext, "id", 11)
            assertThrows(CapabilityUnavailable::class.java) { w.read() }
            w.put(w.userContext, "id", 10); w.put(w.user, "id", -1)
            val calls = w.reads; assertThrows(CapabilityUnavailable::class.java) { w.read() }; assertEquals(calls, w.reads)
            w.put(w.user, "id", 10); w.put(w.snapshot, "active", true)
            assertEquals(true, w.get(w.read(), "isActivated"))
        }
    }

    @Test fun optimizedManualModelRequiresRealManualRuleAndNameResource() {
        val w = QuickSettingsZenFixture(true)
        w.put(w.snapshot, "manualRule", null); assertThrows(CapabilityUnavailable::class.java) { w.read() }
        w.put(w.snapshot, "manualRule", w.rule); w.put(w.resources, "id", 0)
        assertThrows(CapabilityUnavailable::class.java) { w.read() }; assertNull(w.lastMode)
        w.put(w.resources, "id", 42); assertEquals(false, w.get(w.read(), "isActivated"))
    }
}
