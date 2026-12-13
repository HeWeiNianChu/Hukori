package com.hewei.hukori.model

import com.hewei.hukori.model.TelephonyTriggers as T
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TelephonyTriggersTest {
    private fun spec(provider: String, vararg values: Pair<String, String>) = TriggerSpec(provider,
        configuration = values.associate { it.first to JsonPrimitive(it.second) })
    private fun event(provider: String, vararg values: Pair<String, JsonElement>) = TriggerEvent(provider = provider, userId = 0, values = values.toMap())
    @Test fun sevenDefaultsValidateAndRoundtripThroughCommandSharing() {
        assertEquals(7, T.definitions.size)
        val rules = T.definitions.map { definition ->
            CapabilityRules.validate(definition)
            RuleDefinition(id = definition.id, enabled = true, hook = null,
                triggers = listOf(TriggerInstance(spec = requireNotNull(definition.trigger))), actions = listOf(ScriptNode(source = "1")))
        }
        val parsed = CommandTransfer.parse(CommandTransfer.export(rules))
        assertTrue(parsed.issues.toString(), parsed.canImport)
        val actual = CommandTransfer.materialize(parsed).rules
        assertEquals(rules.map { it.triggerInstances().single().spec }, actual.map { it.triggerInstances().single().spec })
        assertTrue(actual.none { it.enabled })
    }
    @Test fun directionSimAndEndScopeDoNotTreatMissingDataAsConnected() {
        val ended = event(T.ENDED, "direction" to JsonPrimitive("OUTGOING"), "connected" to JsonPrimitive(false), "slotIndex" to JsonPrimitive(1))
        assertFalse(T.matches(spec(T.ENDED), ended))
        val all = spec(T.ENDED, "endScope" to "ALL_ATTEMPTS", "direction" to "OUTGOING", "sim" to "SLOT", "slot" to "1")
        assertTrue(T.matches(all, ended))
        assertFalse(T.matches(all, ended.copy(values = ended.values - "slotIndex")))
        assertFalse(T.matches(all, ended.copy(values = ended.values - "direction")))
        assertFalse(T.matches(all, ended.copy(truncated = true)))
        assertTrue(T.matches(spec(T.ENDED), ended.copy(values = ended.values + ("connected" to JsonPrimitive(true)))))
    }
    @Test fun smsScopesRequireExactlyTheirOwnPhaseAndTextFieldsCombine() {
        val normal = spec(T.SMS).copy(textMatchers = mapOf("sender" to TextMatchSpec(listOf("bank")),
            "body" to TextMatchSpec(listOf("first", "second"), TextMatchMode.CONTAINS, MatchCombination.ALL)))
        val sms = event(T.SMS, "sender" to JsonPrimitive("bank"), "body" to JsonPrimitive("first\nsecond"), "phase" to JsonPrimitive("DELIVERY"))
        assertTrue(T.matches(normal, sms)); assertTrue(TriggerTextMatching.prepare(normal)(sms))
        assertFalse(T.matches(normal, sms.copy(values = sms.values + ("phase" to JsonPrimitive("PREFILTER")))))
        assertTrue(T.matches(spec(T.SMS, "receptionScope" to "INCLUDE_BLOCKED"), sms.copy(values = sms.values + ("phase" to JsonPrimitive("PREFILTER")))))
        assertFalse(TriggerTextMatching.prepare(normal)(sms.copy(values = sms.values + ("sender" to JsonPrimitive("other")))))
        assertFalse(TriggerTextMatching.prepare(normal)(sms.copy(values = sms.values + ("body" to JsonPrimitive("first")))))
    }
    @Test fun invalidConfigurationAndOverflowCannotBeSaved() {
        listOf(spec(T.SMS, "receptionScope" to "BLOCKED_ONLY"), spec(T.RINGING, "direction" to "OUTGOING"),
            spec(T.ENDED, "endScope" to "ANY"), spec(T.CONNECTED, "sim" to "UNKNOWN"), spec(T.CONNECTED, "slot" to "8"),
            spec(T.DURATION, "duration" to "0"), spec(T.DURATION, "duration" to "1.5"),
            spec(T.DURATION, "duration" to "9999999999", "unit" to "HOURS"), spec(T.DURATION, "unit" to "DAYS"),
            spec(T.SMS, "sender" to "legacy")).forEach { value ->
            assertThrows(value.toString(), IllegalArgumentException::class.java) { CapabilityRules.validateTrigger(value) }
        }
        assertEquals(1_000L, T.durationMillis(spec(T.DURATION, "duration" to "1", "unit" to "SECONDS")))
        assertEquals(31_536_000_000L, T.durationMillis(spec(T.DURATION, "duration" to "8760", "unit" to "HOURS")))
    }
    @Test fun templatesBindBeforeValidationAndOnlyNewTriggersNeedRuntime39() {
        val template = spec(T.DURATION, "duration" to "{{seconds}}", "unit" to "SECONDS")
        CapabilityRules.validateTrigger(template, template = true)
        val bound = CapabilityRules.bind(template, mapOf("seconds" to JsonPrimitive("90")))
        CapabilityRules.validateTrigger(bound); assertEquals(90_000L, T.durationMillis(bound))
        T.definitions.forEach { definition ->
            val rule = RuleDefinition(hook = null, triggers = listOf(TriggerInstance(component = CapabilityRef(definition.id, definition.version))))
            assertEquals(39, TriggerRuntimeRequirements.minimum(listOf(rule)) { definition })
        }
        assertEquals(11, TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook = null,
            triggers = listOf(TriggerInstance(spec = TriggerSpec(DeviceTriggers.BOOT)))))) { error("direct") })
    }
    @Test fun exactPhoneIdentityCannotBecomeGeneralCrossUserPrivilege() {
        assertTrue(PhoneNativeEvents.accepts(1001, "com.android.phone", setOf("com.android.phone")))
        assertTrue(PhoneNativeEvents.accepts(101001, "com.xiaomi.phone", setOf("com.xiaomi.phone")))
        assertFalse(PhoneNativeEvents.accepts(10123, "com.android.phone", setOf("com.android.phone")))
        assertFalse(PhoneNativeEvents.accepts(1001, "com.android.phone:other", setOf("com.android.phone")))
        assertFalse(PhoneNativeEvents.accepts(1001, "com.android.phone", setOf("other")))
        assertFalse(PhoneNativeEvents.accepts(1001, "com.android.systemui", setOf("com.android.systemui")))
    }
    @Test fun smsWireRejectsTruncationProducerIdsAndUnknownOrOversizedFields() {
        val sms = event(T.SMS, "smsId" to JsonPrimitive("id"), "body" to JsonPrimitive("body"), "sender" to JsonNull,
            "format" to JsonPrimitive("3gpp2"), "phase" to JsonPrimitive("DELIVERY"), "partCount" to JsonPrimitive(255), "receivedAt" to JsonPrimitive(1_000))
        assertTrue(T.validSmsEvent(sms))
        listOf(sms.copy(truncated = true), sms.copy(triggerIds = listOf("forged")),
            sms.copy(values = sms.values + ("eligibleSubscriptions" to JsonArray(emptyList()))),
            sms.copy(values = sms.values + ("partCount" to JsonPrimitive(256))),
            sms.copy(values = sms.values + ("body" to JsonPrimitive("x".repeat(T.MAX_SMS_BYTES + 1)))),
            sms.copy(values = sms.values + ("receivedAt" to JsonPrimitive("1000"))),
            sms.copy(values = sms.values + ("subscriptionId" to JsonPrimitive(-1)))).forEach { assertFalse(T.validSmsEvent(it)) }
    }
    @Test fun telephonyAvailabilityKeepsConcreteErrors() {
        for (provider in T.ids) {
            assertNull(SystemEventAvailability.error(provider, emptyMap()))
            assertEquals("missing", SystemEventAvailability.error(provider, mapOf(provider to "missing")))
        }
        for (key in PhoneNativeEvents.hosts + "phone") assertEquals("not ready",
            SystemEventAvailability.error(T.SMS, mapOf("$key:${T.SMS}" to "not ready")))
        assertTrue(T.ids.all { provider -> NodeContextRegistry.eventFields(provider).map { it.key }.let { it.distinct() == it } })
        assertFalse(NodeContextRegistry.eventFields(T.CONNECTED).any { it.key in setOf("eligibleSubscriptions", "sourceEpoch") })
    }
}
