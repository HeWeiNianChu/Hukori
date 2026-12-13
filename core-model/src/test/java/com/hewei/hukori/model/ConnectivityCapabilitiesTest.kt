package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ConnectivityCapabilitiesTest {
    private fun node(id: String, vararg args: Pair<String, String>) = ScriptNode(provider = id, configuration = args.associate { it.first to JsonPrimitive(it.second) })
    @Test fun specifiedWifiSearchReusesTheExistingSsidBssidCondition() {
        val definition=requireNotNull(ConnectivityCapabilities.definition(ConnectivityCapabilities.WIFI_CONNECTION))
        assertTrue("指定 Wi-Fi" in definition.keywords)
        assertEquals(1,ConnectivityCapabilities.definitions.count { it.script?.provider == ConnectivityCapabilities.WIFI_CONNECTION })
        val plan=ConnectivityCapabilities.parse(node(ConnectivityCapabilities.WIFI_CONNECTION,"ssid" to "Home WiFi","bssid" to "AA:BB:CC:DD:EE:FF"))
        assertEquals(listOf("Home WiFi"),plan.name.patterns);assertEquals("AA:BB:CC:DD:EE:FF",plan.address)
    }
    @Test fun allEighteenDefinitionsResolveRoundTripAndKeepTheirRoles() {
        assertEquals(7, ConnectivityCapabilities.actions.size)
        assertEquals(11, ConnectivityCapabilities.conditions.size)
        assertEquals(18, ConnectivityCapabilities.definitions.size)
        ConnectivityCapabilities.definitions.forEach { d ->
            CapabilityRules.validate(d)
            val n = ScriptNode(component = CapabilityRef(d.id, d.version))
            val rule = RuleDefinition(hook = null, conditions = if(d.kind == CapabilityKind.CONDITION) listOf(n) else emptyList(), actions = if(d.kind == CapabilityKind.ACTION) listOf(n) else emptyList())
            val resolved = CapabilityRules.resolve(rule) { d }
            Wire.validateRule(resolved)
            val body = (resolved.conditions + resolved.actions).single()
            ConnectivityCapabilities.parse(body)
            assertEquals(body, Wire.json.decodeFromString<ScriptNode>(Wire.json.encodeToString(body)))
            assertTrue(CommandTransfer.parse(CommandTransfer.export(listOf(rule))).issues.isEmpty())
            val wrong = resolved.copy(conditions = resolved.actions, actions = resolved.conditions)
            assertThrows(d.id, IllegalArgumentException::class.java) { Wire.validateRule(wrong) }
            assertEquals(d.name, NodeFragment(d.kind, node = body.copy(component = null)).title)
            val outputs = NodeContextRegistry.fields(NodeFragment(d.kind, node = body.copy(component = null)))
            assertTrue(d.id, outputs.isNotEmpty())
        }
    }
    @Test fun simSelectionAndEnumsAreStrictButFiltersMayUseDeferredReferences() {
        val data = ConnectivityCapabilities.control(ConnectivitySwitch.MOBILE_DATA)
        assertEquals(ConnectivitySim.DEFAULT, ConnectivityCapabilities.parse(node(data)).sim)
        assertEquals(1, ConnectivityCapabilities.parse(node(data, "sim" to "SLOT", "slot" to "1")).slot)
        for(slot in listOf("-1", "8", "wrong")) assertThrows(Exception::class.java) { ConnectivityCapabilities.parse(node(data, "slot" to slot)) }
        assertThrows(Exception::class.java) { ConnectivityCapabilities.parse(node(data, "operation" to "wrong")) }
        assertThrows(Exception::class.java) { ConnectivityCapabilities.parse(node(data, "unexpected" to "value")) }
        val wifi = node(ConnectivityCapabilities.WIFI_CONNECTION, "ssid" to "[", "nameMode" to "REGEX_FULL")
        assertThrows(IllegalArgumentException::class.java) { ConnectivityCapabilities.parse(wifi) }
        val deferred = node(ConnectivityCapabilities.WIFI_CONNECTION, "ssid" to "{ssid}", "bssid" to "{address}")
        ConnectivityCapabilities.parse(deferred, deferred = true)
        val source = object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) = if(kind == InputReferences.Kind.CONTEXT) listOf("ssid", "address") else emptyList()
            override fun get(kind: InputReferences.Kind, name: String) = if(kind == InputReferences.Kind.CONTEXT) InputReferences.Value(if(name == "ssid") "My WiFi" else "aa-bb-cc-dd-ee-ff") else null
        }
        val result = ConnectivityCapabilities.resolve(deferred, source)
        assertEquals(listOf("My WiFi"), result.name.patterns)
        assertEquals("AA:BB:CC:DD:EE:FF", result.address)
    }
    @Test fun runtimeGateIncludesNestedAndComponentNodes() {
        val action = node(ConnectivityCapabilities.control(ConnectivitySwitch.WIFI))
        val nested = ScriptNode(provider = FlowCapabilities.IF, configuration = FlowCapabilities.config(FlowSpec(branches = listOf(FlowBranch(condition = FlowCondition(node = ScriptNode(language = Language.MVEL, source = "true")), block = FlowBlock(listOf(action)))))))
        val rule = RuleDefinition(hook = null, actions = listOf(nested))
        assertEquals(28, TriggerRuntimeRequirements.minimum(listOf(rule)) { error("unused") })
        val d = ConnectivityCapabilities.definition(ConnectivityCapabilities.BLUETOOTH_CONNECTION)!!
        val component = RuleDefinition(hook = null, conditions = listOf(ScriptNode(component = CapabilityRef(d.id, d.version))))
        assertEquals(28, TriggerRuntimeRequirements.minimum(listOf(component)) { d })
    }
}
