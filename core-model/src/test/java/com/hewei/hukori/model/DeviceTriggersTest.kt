package com.hewei.hukori.model

import com.hewei.hukori.model.DeviceTriggers as D
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DeviceTriggersTest {
    private fun spec(id: String, vararg pairs: Pair<String, String>) = TriggerSpec(id, configuration = pairs.associate { it.first to JsonPrimitive(it.second) })
    private fun measurement(spec: TriggerSpec, old: Int, next: Int) = TriggerEvent(provider = spec.provider, userId = 0, values =
        if (spec.provider == D.BATTERY_LEVEL) mapOf("oldLevel" to JsonPrimitive(old), "level" to JsonPrimitive(next))
        else mapOf("oldTemperatureTenths" to JsonPrimitive(old), "temperatureTenths" to JsonPrimitive(next)))
    @Test fun sevenBuiltinsValidateAndRoundtripThroughImport() {
        assertEquals(7, D.definitions.size)
        val rules = D.definitions.map { d ->
            CapabilityRules.validate(d)
            val trigger = when (d.trigger!!.provider) {
                D.BATTERY_LEVEL -> spec(D.BATTERY_LEVEL, "change" to "FALLING", "threshold" to "20")
                D.BATTERY_TEMPERATURE -> spec(D.BATTERY_TEMPERATURE, "change" to "RISING", "threshold" to "-5.5")
                D.USB -> spec(D.USB, "state" to "OFF", "kind" to "HOST")
                D.CLIPBOARD -> spec(D.CLIPBOARD, "mode" to "WRITE")
                else -> d.trigger!!
            }
            RuleDefinition(hook = null, enabled = true, triggers = listOf(TriggerInstance(spec = trigger)), actions = listOf(ScriptNode(source = "1")))
        }
        val parsed = CommandTransfer.parse(CommandTransfer.export(rules)); assertTrue(parsed.issues.toString(), parsed.canImport)
        val restored = CommandTransfer.materialize(parsed).rules
        assertEquals(rules.map { it.triggerInstances().single().spec }, restored.map { it.triggerInstances().single().spec })
        assertTrue(restored.none { it.enabled })
    }
    @Test fun fallingThresholdHandlesSkippingEqualityAndRearming() {
        val s = spec(D.BATTERY_LEVEL, "change" to "FALLING", "threshold" to "20")
        val values = listOf(25, 21, 19, 18, 20, 21, 20, 20, 19)
        val matched = values.zipWithNext().filter { D.matches(s, measurement(s, it.first, it.second)) }
        assertEquals(listOf(21 to 19, 21 to 20), matched)
    }
    @Test fun negativeAndZeroTemperaturesAreRealThresholds() {
        val s = spec(D.BATTERY_TEMPERATURE, "change" to "RISING", "threshold" to "-0.1")
        assertEquals(-1, D.threshold(s)); assertTrue(D.matches(s, measurement(s, -2, 1)))
        assertFalse(D.matches(s, measurement(s, -1, 1)))
        val zero = spec(D.BATTERY_TEMPERATURE, "change" to "FALLING", "threshold" to "0")
        assertTrue(D.matches(zero, measurement(zero, 1, 0)))
    }
    @Test fun anyChangeStillRejectsDuplicateOrUnknownReadings() {
        val s = spec(D.BATTERY_LEVEL)
        assertTrue(D.matches(s, measurement(s, 0, 100)))
        assertFalse(D.matches(s, measurement(s, 20, 20)))
        assertFalse(D.matches(s, measurement(s, -1, 20)))
        assertFalse(D.matches(s, TriggerEvent(provider = s.provider, userId = 0)))
    }
    @Test fun usbKindAndStateMustBothMatch() {
        val s = spec(D.USB, "kind" to "HOST", "state" to "OFF")
        val event = TriggerEvent(provider = D.USB, userId = 0, values = mapOf("kind" to JsonPrimitive("HOST"), "enabled" to JsonPrimitive(false)))
        assertTrue(D.matches(s, event))
        assertFalse(D.matches(s, event.copy(values = event.values + ("kind" to JsonPrimitive("DEVICE")))))
        assertFalse(D.matches(s, event.copy(values = event.values + ("enabled" to JsonPrimitive(true)))))
        assertTrue(D.matches(spec(D.USB), event))
    }
    @Test fun clipboardModesDistinguishCopyingTheSameContent() {
        val event = TriggerEvent(provider = D.CLIPBOARD, userId = 0, values = mapOf("contentChanged" to JsonPrimitive(false)))
        assertFalse(D.matches(spec(D.CLIPBOARD), event))
        assertTrue(D.matches(spec(D.CLIPBOARD, "mode" to "WRITE"), event))
        assertTrue(D.matches(spec(D.CLIPBOARD), event.copy(values = mapOf("contentChanged" to JsonPrimitive(true)))))
    }
    @Test fun badConfigurationCannotBeSaved() {
        listOf(spec(D.BATTERY_LEVEL, "change" to "FALLING", "threshold" to "-1"), spec(D.BATTERY_LEVEL, "change" to "RISING", "threshold" to "101"),
            spec(D.BATTERY_LEVEL, "change" to "RISING", "threshold" to "20.5"), spec(D.BATTERY_TEMPERATURE, "change" to "RISING", "threshold" to "1.25"),
            spec(D.BATTERY_TEMPERATURE, "change" to "FALLING", "threshold" to "NaN"), spec(D.BATTERY_TEMPERATURE, "change" to "FALLING", "threshold" to "999999999999"),
            spec(D.USB, "kind" to "OTHER"), spec(D.CLIPBOARD, "mode" to "OTHER"), spec(D.BOOT, "state" to "ON"), spec(D.IME, "state" to "MAYBE")
        ).forEach { assertThrows(it.toString(), IllegalArgumentException::class.java) { CapabilityRules.validateTrigger(it) } }
    }
    @Test fun parameterizedThresholdsBindBeforeRuntimeMatching() {
        val s = spec(D.BATTERY_TEMPERATURE, "change" to "RISING", "threshold" to "{{temperature}}")
        CapabilityRules.validateTrigger(s, template = true)
        val bound = CapabilityRules.bind(s, mapOf("temperature" to JsonPrimitive("40.5")))
        CapabilityRules.validateTrigger(bound)
        assertTrue(D.matches(bound, measurement(bound, 400, 410)))
    }
    @Test fun minimumVersionResolvesReferencesWithoutRaisingOldTriggerRequirements() {
        fun rule(s: TriggerSpec) = RuleDefinition(hook = null, triggers = listOf(TriggerInstance(spec = s)))
        val old = rule(spec(StateTriggers.MOBILE_DATA))
        assertEquals(10, TriggerRuntimeRequirements.minimum(listOf(old)) { error("direct") })
        assertEquals(11, TriggerRuntimeRequirements.minimum(listOf(old, rule(spec(D.BOOT)))) { error("direct") })
        val reference = RuleDefinition(hook = null, triggers = listOf(TriggerInstance(component = CapabilityRef("custom", 1))))
        assertEquals(11, TriggerRuntimeRequirements.minimum(listOf(reference)) { CapabilityDefinition(id = it.id, kind = CapabilityKind.TRIGGER, script = null, trigger = spec(D.IME)) })
        assertEquals(0, TriggerRuntimeRequirements.minimum(listOf(Samples.screen(), Samples.command())) { error("legacy") })
    }
}
