package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class StateTriggersTest {
    @Test fun fourteenUsableBuiltinsRoundtripWithParametersAndImportDisabled() {
        assertEquals(14, StateTriggers.definitions.size)
        val rules = StateTriggers.definitions.map { d ->
            CapabilityRules.validate(d)
            val spec = d.trigger!!.let { if (it.provider == StateTriggers.WIFI_CONNECTION) it.copy(configuration = mapOf("state" to JsonPrimitive("OFF"), "ssid" to JsonPrimitive("Home \"Wi-Fi\""))) else it }
            RuleDefinition(hook = null, enabled = true, triggers = listOf(TriggerInstance(spec = spec)), actions = listOf(ScriptNode(source = "1")))
        }
        val parsed = CommandTransfer.parse(CommandTransfer.export(rules))
        assertTrue(parsed.issues.toString(), parsed.canImport)
        val imported = CommandTransfer.materialize(parsed)
        assertEquals(rules.map { it.triggerInstances().single().spec }, imported.rules.map { it.triggerInstances().single().spec })
        assertTrue(imported.rules.none { it.enabled })
    }
    @Test fun connectionFiltersAreAndedAndUnavailableIdentityNeverMatches() {
        val spec = TriggerSpec(StateTriggers.WIFI_CONNECTION, configuration = mapOf("ssid" to JsonPrimitive("A"), "bssid" to JsonPrimitive("aa-bb-cc-dd-ee-ff"), "state" to JsonPrimitive("OFF")))
        fun event(ssid: JsonElement, bssid: String, enabled: Boolean = false) = TriggerEvent(provider = spec.provider, userId = 0,
            values = mapOf("ssid" to ssid, "bssid" to JsonPrimitive(bssid), "enabled" to JsonPrimitive(enabled)))
        assertTrue(StateTriggers.matches(spec, event(JsonPrimitive("A"), "AA:BB:CC:DD:EE:FF")))
        assertFalse(StateTriggers.matches(spec, event(JsonPrimitive("B"), "AA:BB:CC:DD:EE:FF")))
        assertFalse(StateTriggers.matches(spec, event(JsonNull, "AA:BB:CC:DD:EE:FF")))
        assertFalse(StateTriggers.matches(spec, event(JsonPrimitive("A"), "AA:BB:CC:DD:EE:FF", true)))
        assertFalse(StateTriggers.matches(spec, event(JsonPrimitive("A"), "AA:BB:CC:DD:EE:FF").copy(truncated = true)))
    }
    @Test fun simScopeUsesCapturedDefaultAndStableSlotRatherThanAvailability() {
        val spec = TriggerSpec(StateTriggers.MOBILE_DATA)
        val event = TriggerEvent(provider = spec.provider, userId = 0, values = mapOf("enabled" to JsonPrimitive(true), "slotIndex" to JsonPrimitive(1), "defaultDataSim" to JsonPrimitive(false)))
        assertFalse(StateTriggers.matches(spec, event))
        assertTrue(StateTriggers.matches(spec.copy(configuration = mapOf("sim" to JsonPrimitive("SLOT"), "slot" to JsonPrimitive("1"))), event))
        assertTrue(StateTriggers.matches(spec, event.copy(values = event.values + ("defaultDataSim" to JsonPrimitive(true)))))
    }
    @Test fun malformedParametersFailButTemplatesRemainBindable() {
        val spec = TriggerSpec(StateTriggers.BLUETOOTH_CONNECTION)
        listOf(mapOf("state" to JsonPrimitive("MAYBE")), mapOf("deviceAddress" to JsonPrimitive("abc")), mapOf("unexpected" to JsonPrimitive("x")), mapOf("state" to JsonPrimitive(true))).forEach { config ->
            assertThrows(IllegalArgumentException::class.java) { CapabilityRules.validateTrigger(spec.copy(configuration = config)) }
        }
        val template = spec.copy(configuration = mapOf("deviceName" to JsonPrimitive("{{device}}")))
        CapabilityRules.validateTrigger(template, template = true)
        assertEquals(JsonPrimitive("耳机"), CapabilityRules.bind(template, mapOf("device" to JsonPrimitive("耳机"))).configuration["deviceName"])
        assertEquals("Home", StateTriggers.ssid("\"Home\"")); assertNull(StateTriggers.ssid("<unknown ssid>"))
    }
    @Test fun runtimeRequirementResolvesPinnedComponentsAndKeepsLegacyRulesCompatible() {
        val direct = RuleDefinition(hook = null, triggers = listOf(TriggerInstance(spec = TriggerSpec(StateTriggers.VPN))))
        assertTrue(StateTriggers.requiresCurrentRuntime(listOf(direct)) { error("not referenced") })
        val reference = direct.copy(triggers = listOf(TriggerInstance(component = CapabilityRef("custom.vpn", 1))))
        assertTrue(StateTriggers.requiresCurrentRuntime(listOf(reference)) { CapabilityDefinition(id = it.id, kind = CapabilityKind.TRIGGER, script = null, trigger = TriggerSpec(StateTriggers.VPN)) })
        assertFalse(StateTriggers.requiresCurrentRuntime(listOf(Samples.screen(), Samples.command())) { error("not referenced") })
    }
    @Test fun catalogContainsUserSearchTermsWithoutSplittingStateCombinations() {
        val words = StateTriggers.definitions.flatMap { it.keywords }.toSet()
        assertTrue(words.containsAll(listOf("WiFi设置", "蓝牙断开设置", "免打扰设置", "暗色模式设置", "VPN断开连接")))
        assertEquals(StateTriggers.ids, StateTriggers.definitions.map { it.trigger!!.provider }.toSet())
    }
    @Test fun vpnOptionalApplicationMatchesExactlyAndHasAProtocolFence() {
        val any = TriggerSpec(StateTriggers.VPN)
        val selected = any.copy(configuration = mapOf("packageName" to JsonPrimitive("com.example.a")))
        CapabilityRules.validateTrigger(selected)
        fun event(pkg: JsonElement) = TriggerEvent(provider = StateTriggers.VPN, userId = 0,
            values = mapOf("enabled" to JsonPrimitive(true), "packageName" to pkg))
        assertTrue(StateTriggers.matches(any, event(JsonNull)))
        assertTrue(StateTriggers.matches(selected, event(JsonPrimitive("com.example.a"))))
        assertFalse(StateTriggers.matches(selected, event(JsonPrimitive("com.example.b"))))
        assertFalse(StateTriggers.matches(selected, event(JsonNull)))
        assertThrows(IllegalArgumentException::class.java) {
            CapabilityRules.validateTrigger(selected.copy(configuration = mapOf("packageName" to JsonPrimitive("invalid"))))
        }
        val rule = RuleDefinition(enabled = true, hook = null, triggers = listOf(TriggerInstance(spec = selected)))
        assertEquals(71, TriggerRuntimeRequirements.minimum(listOf(rule)) { error("native") })
        val auth = TriggerSpec(Providers.AUTHENTICATION, authentication = AuthenticationSpec(failureThreshold = 3))
        CapabilityRules.validateTrigger(auth)
        val authenticationRule = rule.copy(triggers = listOf(TriggerInstance(spec = auth)))
        assertEquals(71, TriggerRuntimeRequirements.minimum(listOf(authenticationRule)) { error("native") })
        for (invalid in listOf(0, -1, AuthenticationSpec.MAX_FAILURE_THRESHOLD + 1)) {
            assertThrows(IllegalArgumentException::class.java) { CapabilityRules.validateTrigger(auth.copy(authentication = auth.authentication.copy(failureThreshold = invalid))) }
        }
        assertNull(Wire.json.decodeFromString<AuthenticationSpec>("{}").failureThreshold)
    }

}
