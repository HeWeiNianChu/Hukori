package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VariableNfcTriggersTest {
    @Test fun defaultsAreAnyAndExactFiltersKeepRenameAndUidSemantics() {
        val variable=TriggerEvent(provider=VariableTriggers.ID,userId=0,values=mapOf("name" to JsonPrimitive("new"),"oldName" to JsonPrimitive("old")))
        assertTrue(VariableTriggers.matches(TriggerSpec(VariableTriggers.ID),variable))
        for(name in listOf("old","new"))assertTrue(VariableTriggers.matches(TriggerSpec(VariableTriggers.ID,configuration=mapOf("name" to JsonPrimitive(name))),variable))
        assertFalse(VariableTriggers.matches(TriggerSpec(VariableTriggers.ID,configuration=mapOf("name" to JsonPrimitive("ne"))),variable))
        val nfc=TriggerEvent(provider=NfcTriggers.ID,userId=0,values=mapOf("uid" to JsonPrimitive("04AABB00")))
        assertTrue(NfcTriggers.matches(TriggerSpec(NfcTriggers.ID),nfc))
        assertTrue(NfcTriggers.matches(TriggerSpec(NfcTriggers.ID,configuration=mapOf("uid" to JsonPrimitive("04-aa:bb 00"))),nfc))
        assertFalse(NfcTriggers.matches(TriggerSpec(NfcTriggers.ID),nfc.copy(truncated=true)))
        assertFalse(NfcTriggers.matches(TriggerSpec(NfcTriggers.ID),nfc.copy(values=mapOf("uid" to JsonPrimitive("")))))
        listOf("F","0XAF","GH","F".repeat(130)).forEach { assertThrows(IllegalArgumentException::class.java) { NfcTriggers.normalize(it) } }
    }
    @Test fun newTriggersAreNativeTemplatesWithRealContextContracts() {
        for(d in listOf(VariableTriggers.definition,NfcTriggers.definition)) {
            CapabilityRules.validate(d)
            val spec=requireNotNull(d.trigger)
            assertTrue(spec.configuration.isEmpty());assertTrue(d.parameters.isEmpty())
            assertTrue(spec.provider in Providers.triggers)
            val fields=NodeContextRegistry.eventFields(spec.provider)
            assertEquals(fields.size,fields.map{it.key}.distinct().size)
            assertTrue(fields.any{it.key=="triggerTags" && it.type=="List"})
        }
        assertEquals("String",NodeContextRegistry.eventFields(NfcTriggers.ID).single{it.key=="uid"}.type)
    }
    @Test fun combinedProtocolCannotAdvertiseTheNewContractsToOlderGestureBackends() {
        val definitions=listOf(VariableTriggers.definition,NfcTriggers.definition,TriggerTags.definition)+ShortcutCapabilities.definitions
        for(definition in definitions) {
            val rule=when(definition.kind) {
                CapabilityKind.TRIGGER -> RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=requireNotNull(definition.trigger))))
                CapabilityKind.CONDITION -> RuleDefinition(hook=null,conditions=listOf(requireNotNull(definition.script)))
                else -> RuleDefinition(hook=null,actions=listOf(requireNotNull(definition.script)))
            }
            assertEquals(definition.name,60,TriggerRuntimeRequirements.minimum(listOf(rule)){error("unexpected component")})
        }
    }
    @Test fun waitWakeAndQuitSourcesRetainTheNfcAndVariableProtocolRequirement() {
        for (definition in listOf(VariableTriggers.definition, NfcTriggers.definition)) {
            for (component in listOf(false, true)) for (quit in listOf(false, true)) {
                val event = if (component) TriggerInstance(component = CapabilityRef(definition.id, definition.version))
                    else TriggerInstance(spec = requireNotNull(definition.trigger))
                val condition = FlowCondition(node = ScriptNode(provider = ControlCapabilities.RULE_ENABLED,
                    configuration = mapOf("ruleId" to JsonPrimitive("observed-rule"))))
                val wait = ControlCapabilities.withWait(ScriptNode(provider = ControlCapabilities.WAIT), WaitUntilSpec(
                    condition = condition, wakeEvents = if (quit) emptyList() else listOf(event),
                    quitEnabled = quit, quitEvents = if (quit) listOf(event) else emptyList()))
                ControlCapabilities.validate(wait, template = false)
                val wrapped = CapabilityDefinition(id = "owned.wait.${definition.id}.$component.$quit",
                    kind = CapabilityKind.ACTION, name = "Owned wait", script = wait)
                val resolve: (CapabilityRef) -> CapabilityDefinition = { ref ->
                    if (ref.id == wrapped.id) wrapped else requireNotNull(BuiltinCapabilities.find(ref.id, ref.version))
                }
                // Include a custom component whose waiting events appear only after resolution.
                for (action in listOf(wait, ScriptNode(component = CapabilityRef(wrapped.id, wrapped.version)))) {
                    val rule = RuleDefinition(hook = null, actions = listOf(action))
                    assertEquals(60, TriggerRuntimeRequirements.minimum(listOf(rule), resolve))
                }
            }
        }
    }

}
