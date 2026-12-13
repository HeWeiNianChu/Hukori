package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import com.hewei.hukori.model.DeviceAppControls as D

class DeviceAppControlsTest {
    private fun node(id: String, vararg fields: Pair<String, String>) = ScriptNode(provider = id,
        configuration = fields.associate { (k, v) -> k to JsonPrimitive(v) })
    private val refs = object : InputReferences.Source {
        override fun names(kind: InputReferences.Kind) = listOf("targets", "hidden")
        override fun get(kind: InputReferences.Kind, name: String): InputReferences.Value? {
            check(name == "targets") { "read hidden field $name" }
            return InputReferences.Value(listOf("com.example.first", "com.example.second"))
        }
    }

    @Test fun everyNativeAndComponentNodeRoundTripsWithCorrectKindAndVersion() {
        assertEquals(6, D.actions.size)
        assertEquals(8, D.conditions.size)
        assertEquals(D.providers, D.definitions.map { it.script!!.provider }.toSet())
        for (d in D.definitions) {
            CapabilityRules.validate(d)
            val provider = d.script!!.provider
            assertEquals(d, BuiltinCapabilities.find(d.id, d.version))
            assertEquals(provider == D.REMOVE_TASKS, provider in SystemControls.pages)
            val key = D.targetField(provider, false)
            val params = key?.let { mapOf(it to JsonPrimitive("com.example.fixture")) }.orEmpty()
            val native = d.script!!.copy(configuration = params)
            val component = ScriptNode(component = CapabilityRef(d.id, d.version, params))
            for (body in listOf(native, component)) {
                val rule = if (provider in D.actions) RuleDefinition(hook = null, actions = listOf(body))
                    else RuleDefinition(hook = null, conditions = listOf(body.copy(invert = true)))
                val resolved = CapabilityRules.resolve(rule) { d }
                Wire.validateRule(resolved)
                assertEquals(if (provider == D.VPN) StateTriggers.VPN_APPLICATION_RUNTIME_VERSION else D.MIN_RUNTIME_VERSION,
                    TriggerRuntimeRequirements.minimum(listOf(rule)) { d })
                assertEquals(rule, Wire.json.decodeFromString<RuleDefinition>(Wire.json.encodeToString(RuleDefinition.serializer(), rule)))
            }
            if (key != null && provider != D.VPN) assertThrows(IllegalArgumentException::class.java) { SystemControls.parse(node(provider)) }
        }
    }

    @Test fun profileTargetsRequireDirectoryProtocolForNativeAndComponentNodes() {
        val profile = ApplicationProfileKey("a".repeat(32), 42)
        val inputs = (D.batchActions + D.packageConditions).map { it to false } + (D.REMOVE_TASKS to true)
        for ((provider, allTasks) in inputs) {
            val definition = D.definitions.single { it.script!!.provider == provider }
            val key = requireNotNull(D.targetField(provider, allTasks))
            for (qualified in listOf(false, true)) {
                val target = if (qualified) profile.qualify("com.example.fixture") else "com.example.fixture"
                val params = mapOf(key to JsonPrimitive(target)) +
                    if (allTasks) mapOf("scope" to JsonPrimitive("ALL")) else emptyMap()
                val native = ScriptNode(provider = provider, configuration = params)
                val component = ScriptNode(component = CapabilityRef(definition.id, definition.version, params))
                for (body in listOf(native, component)) {
                    val rule = if (provider in D.actions) RuleDefinition(hook = null, actions = listOf(body))
                        else RuleDefinition(hook = null, conditions = listOf(body.copy(invert = true)))
                    val resolved = CapabilityRules.resolve(rule) { definition }
                    Wire.validateRule(resolved)
                    assertEquals(if (qualified) ApplicationSetCapabilities.PROFILE_RUNTIME_VERSION else D.MIN_RUNTIME_VERSION,
                        TriggerRuntimeRequirements.minimum(listOf(rule)) { definition })
                    val resolvedNode = (resolved.actions + resolved.conditions).single()
                    assertEquals(target, SystemControls.parse(resolvedNode).text(key))
                }
            }
        }
    }

    @Test fun changingUnitsAndScopeRetainsButNeverResolvesHiddenDrafts() {
        val wifi = SystemControls.resolve(node(D.WIFI, "dbm" to "{hidden}"), refs)
        assertEquals("3", wifi.text("level"))
        assertEquals("GE", wifi.text("compare"))
        val dbm = SystemControls.resolve(node(D.WIFI, "unit" to "DBM", "level" to "{hidden}"), refs)
        assertEquals("-70", dbm.text("dbm"))
        val selected = SystemControls.resolve(node(D.REMOVE_TASKS, "packages" to "{targets}", "excludedPackages" to "{hidden}"), refs)
        assertEquals("com.example.first\ncom.example.second", selected.text("packages"))
        assertEquals("{hidden}", selected.text("excludedPackages"))
        val all = SystemControls.resolve(node(D.REMOVE_TASKS, "scope" to "ALL", "packages" to "{hidden}"), refs)
        assertEquals("ON", all.text("keepVisible"))
        for (id in D.packageConditions) assertThrows(IllegalArgumentException::class.java) {
            SystemControls.parse(node(id, "packageName" to "com.one\ncom.two"))
        }
        for (bad in listOf("-1", "5", "2.5")) assertThrows(IllegalArgumentException::class.java) {
            SystemControls.parse(node(D.WIFI, "level" to bad))
        }
        for (id in D.conditions - D.WIFI) {
            val p = SystemControls.parse(node(id), template = true)
            assertTrue(p.state(true)); assertFalse(p.state(false))
        }
    }
    @Test fun emptyVpnApplicationPreservesLegacyRequirementAndRejectsProfileQualification() {
        val plan = SystemControls.parse(node(D.VPN))
        assertEquals("", plan.text("packageName"))
        assertEquals(D.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(
            RuleDefinition(hook = null, conditions = listOf(node(D.VPN))))) { error("native") })
        assertThrows(IllegalArgumentException::class.java) {
            SystemControls.parse(node(D.VPN, "packageName" to "com.example.vpn@other"))
        }
    }
}
