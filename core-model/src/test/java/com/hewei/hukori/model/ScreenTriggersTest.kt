package com.hewei.hukori.model

import com.hewei.hukori.model.ScreenTriggers as S
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenTriggersTest {
    private fun spec(id: String, vararg values: Pair<String, String>) = TriggerSpec(id, configuration = values.associate { it.first to JsonPrimitive(it.second) })
    @Test fun defaultsAndConfiguredTriggersRoundtripThroughSharing() {
        assertEquals(5, S.definitions.size)
        S.definitions.forEach { CapabilityRules.validate(it) }
        val configured = listOf(spec(S.ORIENTATION, "orientation" to "270"), spec(S.STATE, "state" to "OFF"),
            spec(S.DURATION, "mode" to "BOOT_TOTAL", "duration" to "2", "unit" to "HOURS"), spec(S.UNLOCK, "mode" to "FIRST_BOOT"), spec(S.HEADSET, "kind" to "USB", "state" to "OFF"))
        val rules = configured.map { CapabilityRules.validateTrigger(it); RuleDefinition(hook = null, enabled = true, triggers = listOf(TriggerInstance(spec = it)), actions = listOf(ScriptNode(source = "1"))) }
        val parsed = CommandTransfer.parse(CommandTransfer.export(rules)); assertTrue(parsed.issues.toString(), parsed.canImport)
        val restored = CommandTransfer.materialize(parsed).rules
        assertEquals(configured, restored.map { it.triggerInstances().single().spec }); assertTrue(restored.none { it.enabled })
    }
    @Test fun invalidDurationsAndUnknownOptionsAreRejected() {
        listOf("0", "-1", "1.5", "99999999999", "NaN", "").forEach {
            assertThrows(IllegalArgumentException::class.java) { CapabilityRules.validateTrigger(spec(S.DURATION, "duration" to it)) }
        }
        listOf(spec(S.ORIENTATION, "orientation" to "45"), spec(S.STATE, "state" to "DOZE"), spec(S.DURATION, "unit" to "DAYS"),
            spec(S.DURATION, "mode" to "ALL_TIME"), spec(S.UNLOCK, "mode" to "AUTHENTICATED"), spec(S.HEADSET, "kind" to "BLUETOOTH"), spec(S.STATE, "extra" to "1")
        ).forEach { assertThrows(IllegalArgumentException::class.java) { CapabilityRules.validateTrigger(it) } }
    }
    @Test fun defaultsUseOneMinuteAndUnitsHaveAnOverflowBound() {
        assertEquals(60_000L, S.durationMillis(spec(S.DURATION)))
        assertEquals(3_600_000L, S.durationMillis(spec(S.DURATION, "unit" to "HOURS")))
        assertNull(S.durationMillis(spec(S.DURATION, "duration" to "8761", "unit" to "HOURS")))
    }
    @Test fun componentParametersBindBeforeValidationAndMatching() {
        val template = spec(S.DURATION, "duration" to "{{minutes}}")
        CapabilityRules.validateTrigger(template, true)
        val bound = CapabilityRules.bind(template, mapOf("minutes" to JsonPrimitive("5")))
        CapabilityRules.validateTrigger(bound); assertEquals(300_000L, S.durationMillis(bound))
    }
    @Test fun firstUnlockAndHeadsetTypeFiltersAreIndependent() {
        val unlock = TriggerEvent(provider = S.UNLOCK, userId = 0, values = mapOf("firstInBoot" to JsonPrimitive(false)))
        assertTrue(S.matches(spec(S.UNLOCK), unlock)); assertFalse(S.matches(spec(S.UNLOCK, "mode" to "FIRST_BOOT"), unlock))
        val unplug = TriggerEvent(provider = S.HEADSET, userId = 0, values = mapOf("kind" to JsonPrimitive("USB"), "enabled" to JsonPrimitive(false)))
        assertTrue(S.matches(spec(S.HEADSET, "kind" to "USB", "state" to "OFF"), unplug))
        assertFalse(S.matches(spec(S.HEADSET, "kind" to "ANALOG"), unplug)); assertFalse(S.matches(spec(S.HEADSET, "state" to "ON"), unplug))
    }
    @Test fun orientationMustBeAKnownTransition() {
        fun event(old: Int, next: Int) = TriggerEvent(provider = S.ORIENTATION, userId = 0, values = mapOf("oldOrientation" to JsonPrimitive(old), "orientation" to JsonPrimitive(next)))
        assertTrue(S.matches(spec(S.ORIENTATION, "orientation" to "90"), event(0, 90)))
        assertFalse(S.matches(spec(S.ORIENTATION), event(-1, 90))); assertFalse(S.matches(spec(S.ORIENTATION), event(90, 90)))
        assertFalse(S.matches(spec(S.ORIENTATION, "orientation" to "180"), event(0, 90)))
    }
    @Test fun runtimeVersionOnlyRaisesForNewProvidersIncludingReferences() {
        fun rule(s: TriggerSpec) = RuleDefinition(hook = null, triggers = listOf(TriggerInstance(spec = s)))
        assertEquals(10, TriggerRuntimeRequirements.minimum(listOf(rule(spec(StateTriggers.WIFI)))) { error("direct") })
        assertEquals(11, TriggerRuntimeRequirements.minimum(listOf(rule(spec(DeviceTriggers.POWER)))) { error("direct") })
        assertEquals(12, TriggerRuntimeRequirements.minimum(listOf(rule(spec(S.STATE)))) { error("direct") })
        val referenced = RuleDefinition(hook = null, triggers = listOf(TriggerInstance(component = CapabilityRef("screen", 1))))
        assertEquals(12, TriggerRuntimeRequirements.minimum(listOf(referenced)) { CapabilityDefinition(id = it.id, kind = CapabilityKind.TRIGGER, script = null, trigger = spec(S.UNLOCK)) })
    }
}
