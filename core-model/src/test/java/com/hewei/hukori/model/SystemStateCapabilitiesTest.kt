package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SystemStateCapabilitiesTest {
    private fun node(id: String, vararg values: Pair<String, String>) = ScriptNode(provider = id, configuration = values.associate { it.first to JsonPrimitive(it.second) })
    @Test fun allThirteenContractsKeepTheirRolesAndRuntimeThroughWireAndComponents() {
        val s = SystemStateCapabilities
        assertEquals(7, s.actions.size); assertEquals(6, s.conditions.size)
        for(d in s.definitions) {
            CapabilityRules.validate(d)
            val id = d.script!!.provider
            val args = when(id) {
                in s.applications -> mapOf("packageName" to JsonPrimitive("com.hewei.fixture"))
                s.CONNECT -> mapOf("networkId" to JsonPrimitive("42"), "ssid" to JsonPrimitive("fixture"))
                else -> emptyMap()
            }
            val body = ScriptNode(component = CapabilityRef(d.id, d.version, args))
            val rule = RuleDefinition(hook = null, conditions = if(id in s.conditions) listOf(body) else emptyList(), actions = if(id in s.actions) listOf(body) else emptyList())
            val resolved = CapabilityRules.resolve(rule) { d }; Wire.validateRule(resolved)
            assertEquals(s.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(rule)) { d })
            assertEquals(resolved, Wire.json.decodeFromString<RuleDefinition>(Wire.json.encodeToString(resolved)))
            assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(resolved.copy(conditions = resolved.actions, actions = resolved.conditions)) }
            assertEquals(d.name, NodeFragment(d.kind, node = (resolved.conditions + resolved.actions).single().copy(component = null)).title)
        }
    }
    @Test fun invalidChoicesAmbiguousPackagesAndStaleNetworkInputsAreNotSilentlyAccepted() {
        val s = SystemStateCapabilities
        for(id in s.applications) for(pkg in listOf("", "com..app", "com.a\ncom.b"))
            assertThrows(IllegalArgumentException::class.java) { s.parse(node(id, "packageName" to pkg)) }
        for((id, key) in listOf(s.DARK to "operation", s.ROTATION to "rotation", s.ORIENTATION to "orientation", s.PLUGGED to "state", s.DATA_SIM to "selection"))
            assertThrows(IllegalArgumentException::class.java) { s.parse(node(id, key to "unknown")) }
        for(id in listOf("-1", "1.2", "", "2147483648")) assertThrows(IllegalArgumentException::class.java) { s.parse(node(s.CONNECT, "networkId" to id, "ssid" to "fixture")) }
        assertThrows(IllegalArgumentException::class.java) { s.parse(node(s.CONNECT, "networkId" to "1", "ssid" to "")) }
        assertThrows(IllegalArgumentException::class.java) { s.parse(node(s.DATA_SIM, "slot" to "0")) }
        assertThrows(IllegalArgumentException::class.java) { s.parse(node(s.RECENTS, "toggle" to "true")) }
    }
    @Test fun deferredFieldsResolveButHiddenSlotNeverReadsAnUnusedReference() {
        val s = SystemStateCapabilities
        val source = object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) = listOf("pkg", "id", "ssid")
            override fun get(kind: InputReferences.Kind, name: String) = when(name) {
                "pkg" -> InputReferences.Value("com.hewei.fixture")
                "id" -> InputReferences.Value(3)
                "ssid" -> InputReferences.Value("fixture")
                else -> error("unused reference must not resolve")
            }
        }
        assertEquals("com.hewei.fixture", SystemControls.resolve(node(s.RUNNING, "packageName" to "{pkg}"), source).text("packageName"))
        val wifi = node(s.CONNECT, "networkId" to "{id}", "ssid" to "{ssid}")
        s.parse(wifi, deferred = true)
        assertEquals(3, SystemControls.resolve(wifi, source).int("networkId"))
        assertEquals("NEXT", SystemControls.resolve(node(s.DATA_SIM, "selection" to "NEXT", "slot" to "{missing}"), source).text("selection"))
        assertTrue(s.definition(s.DARK)!!.keywords.contains("夜间模式"))
        assertTrue(s.definition(s.RECENTS)!!.keywords.contains("最新任务"))
    }
}
