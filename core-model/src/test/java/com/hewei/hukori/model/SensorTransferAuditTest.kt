package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class SensorTransferAuditTest {
    private fun arguments(provider: String) = buildMap {
        val sensor = SensorCapabilities.sensor(provider)
        if (SensorCapabilities.isControl(provider)) put("operation", JsonPrimitive(if (sensor == SensorCapabilities.Sensor.APP) "RESET" else "TOGGLE"))
        if (provider in SensorCapabilities.conditions) put("state", JsonPrimitive(if (sensor == SensorCapabilities.Sensor.APP) "ACTIVE" else "OFF"))
        if (sensor != SensorCapabilities.Sensor.ALL) {
            put("user", JsonPrimitive("SPECIFIC"))
            put("userId", JsonPrimitive("{sensorUser}"))
        }
        if (sensor == SensorCapabilities.Sensor.APP) put("packageName", JsonPrimitive("{sensorPackage}"))
    }

    private fun roundTrip(component: Boolean) {
        val nodes = SensorCapabilities.definitions.map { definition ->
            val provider = requireNotNull(definition.script).provider
            val node = ScriptNode(outputKey = "sensor_${SensorCapabilities.sensor(provider).key}_${if (provider in SensorCapabilities.conditions) "match" else if (SensorCapabilities.isControl(provider)) "control" else "read"}", note = "保留传感器配置", timeoutMs = 2345)
            if (component) node.copy(component = CapabilityRef(definition.id, definition.version, arguments(provider)))
            else node.copy(provider = provider, configuration = arguments(provider))
        }
        val rule = RuleDefinition(hook = null, enabled = false, automatic = true,
            actions = nodes.filterIndexed { index, _ -> SensorCapabilities.definitions[index].kind == CapabilityKind.ACTION },
            conditions = nodes.filterIndexed { index, _ -> SensorCapabilities.definitions[index].kind == CapabilityKind.CONDITION })
        val preview = CommandTransfer.parse(CommandTransfer.export(listOf(rule)))
        assertTrue(preview.issues.toString(), preview.canImport)
        assertEquals(rule, preview.rules.single())
        val imported = CommandTransfer.materialize(preview).rules.single()
        assertNotEquals(rule.id, imported.id)
        val originals = rule.conditions + rule.actions
        val copies = imported.conditions + imported.actions
        originals.zip(copies).forEach { (old, new) ->
            assertNotEquals(old.id, new.id)
            assertEquals(old.copy(id = new.id), new)
        }
        val resolved = CapabilityRules.resolve(imported) { requireNotNull(BuiltinCapabilities.find(it.id, it.version)) }
        Wire.validateRule(resolved)
        assertEquals(SensorCapabilities.MIN_RUNTIME_VERSION,
            TriggerRuntimeRequirements.minimum(listOf(imported)) { requireNotNull(BuiltinCapabilities.find(it.id, it.version)) })
        val source = object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) = if (kind == InputReferences.Kind.CONTEXT) setOf("sensorUser", "sensorPackage") else emptySet()
            override fun get(kind: InputReferences.Kind, name: String) = InputReferences.Value(if (name == "sensorUser") 10 else "com.hewei.hukori.fixture")
        }
        (resolved.conditions + resolved.actions).forEach { node ->
            val plan = SystemControls.resolve(node, source)
            val sensor = SensorCapabilities.sensor(node.provider)
            if (sensor != SensorCapabilities.Sensor.ALL) assertEquals(10, SensorCapabilities.selectedUser(plan, 0))
            if (sensor == SensorCapabilities.Sensor.APP) assertEquals("com.hewei.hukori.fixture", plan.text("packageName"))
            arguments(node.provider).filterKeys { it in setOf("operation", "state") }.forEach { (key, value) -> assertEquals(value.content, plan.text(key)) }
            val kind = if (node.provider in SensorCapabilities.conditions) CapabilityKind.CONDITION else CapabilityKind.ACTION
            assertEquals(node.outputKey, NodeContextRegistry.rawFields(NodeFragment(kind, node = node.copy(component = null)), null).single().key)
        }
    }

    @Test fun nativeNonDefaultParametersReferencesAndOutputNamesSurviveShareImport() = roundTrip(false)
    @Test fun builtinInstancesKeepNonDefaultArgumentsAndVersionGateAfterShareImport() = roundTrip(true)
}
