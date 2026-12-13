package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CapabilityModelTest {
    private val definition=CapabilityDefinition(id="custom.greeting",name="问候",parameters=listOf(ParameterField("name","名字",required=true)),script=ScriptNode(source="hukori.params.name"))
    @Test fun parametersStayDataAndInstancesAreIsolated() {
        val source="'; throw new Error('injected'); '"
        val a=ScriptNode(component=CapabilityRef(definition.id,1,mapOf("name" to JsonPrimitive(source))))
        val b=ScriptNode(component=CapabilityRef(definition.id,1,mapOf("name" to JsonPrimitive("B"))))
        val resolved=CapabilityRules.resolve(RuleDefinition(hook=null,actions=listOf(a,b))){definition}
        assertEquals(listOf("hukori.params.name","hukori.params.name"),resolved.actions.map{it.source})
        assertEquals(source,resolved.actions[0].boundParameters["name"]!!.jsonPrimitive.content)
        assertEquals("B",resolved.actions[1].boundParameters["name"]!!.jsonPrimitive.content)
    }
    @Test fun requiredTypeAndUnknownParametersFail() {
        assertThrows(IllegalArgumentException::class.java){CapabilityRules.arguments(definition,emptyMap())}
        assertThrows(IllegalArgumentException::class.java){CapabilityRules.arguments(definition,mapOf("name" to JsonPrimitive(3)))}
        assertThrows(IllegalArgumentException::class.java){CapabilityRules.arguments(definition,mapOf("name" to JsonPrimitive("a"),"unknown" to JsonNull))}
        val multi=definition.copy(parameters=listOf(ParameterField("items","选项",ParameterType.MULTI_CHOICE,choices=listOf("a","b"))))
        assertThrows(IllegalArgumentException::class.java){CapabilityRules.arguments(multi,mapOf("items" to JsonArray(listOf(JsonPrimitive("c")))))}
    }
    @Test fun numericAndBooleanParametersPreserveTheirDeclaredType() {
        listOf(ParameterType.INTEGER to JsonPrimitive(7), ParameterType.DECIMAL to JsonPrimitive(1.5),
            ParameterType.BOOLEAN to JsonPrimitive(true)).forEach { (type, value) ->
            val d = definition.copy(parameters = listOf(ParameterField("value", "值", type)))
            assertEquals(value, CapabilityRules.arguments(d, mapOf("value" to value))["value"])
            assertThrows(IllegalArgumentException::class.java) {
                CapabilityRules.arguments(d, mapOf("value" to JsonPrimitive(value.content)))
            }
        }
    }
    @Test fun triggerBindingIsWholeValueAndEscaped() {
        val value="custom.\"action\\name"
        val spec=TriggerSpec(Providers.BROADCAST,broadcast=BroadcastSpec(setOf("{{action}}")))
        assertEquals(setOf(value),CapabilityRules.bind(spec,mapOf("action" to JsonPrimitive(value))).broadcast.actions)
        assertThrows(IllegalArgumentException::class.java){CapabilityRules.bind(spec,mapOf("action" to JsonArray(emptyList())))}
    }
    @Test fun sharesCarryPinnedDependenciesAndImportDisabled() {
        val original=RuleDefinition(hook=null,enabled=true,actions=listOf(ScriptNode(component=CapabilityRef(definition.id,1,mapOf("name" to JsonPrimitive("A"))))))
        assertThrows(IllegalStateException::class.java){CommandTransfer.export(listOf(original))}
        val preview=CommandTransfer.parse(CommandTransfer.export(listOf(original),components=listOf(definition)))
        assertEquals(definition,preview.components.single())
        val imported=CommandTransfer.materialize(preview)
        assertFalse(imported.rules.single().enabled)
        assertEquals(original.actions.single().component,imported.rules.single().actions.single().component)
    }
    @Test fun emptyAutoDraftRetainsItsIdentityAndLegacyRulesStillWork() {
        val draft=RuleDefinition(hook=null,triggers=emptyList(),automatic=true,enabled=false)
        assertFalse(draft.isCommand);Wire.validateRule(draft)
        assertThrows(IllegalArgumentException::class.java){Wire.validateRule(draft.copy(enabled=true))}
        assertEquals("legacy-hook",Samples.screen().triggerInstances().single().id)
        assertTrue(Samples.command().isCommand)
    }
    @Test fun builtinsDescribeAuthenticationWithoutCombinationExplosion() {
        val auth=BuiltinCapabilities.definitions.single{it.trigger?.provider==Providers.AUTHENTICATION}
        assertEquals(5,auth.trigger!!.authentication.methods.size)
        assertEquals(2,auth.trigger.authentication.results.size)
        BuiltinCapabilities.definitions.forEach(CapabilityRules::validate)
    }
}
