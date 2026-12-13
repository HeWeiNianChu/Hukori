package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VariableModelTest {
    @Test fun shortxAllNumericEnumsImportAndStayInTheirScope() {
        for(op in 0..15) {
            val n=ShortXVariableImport.node(buildJsonObject{put("@type","WriteGlobalVar");put("varName","name");put("op",op)},false)
            assertEquals("variable.global.update",n.provider);assertEquals(op,n.configuration.getValue("legacyOp").jsonPrimitive.int)
        }
        for(op in 0..12)for(scope in listOf("Global","Local")) {
            val n=ShortXVariableImport.node(buildJsonObject{put("@type","Evaluate${scope}Var");put("varName","name");put("op",op)},true)
            assertEquals("variable.${scope.lowercase()}.compare",n.provider);assertEquals(VariableOperations.comparisons[op],n.configuration.getValue("operation").jsonPrimitive.content)
        }
    }
    @Test fun shareNeverContainsLiveObjectStateAndOldParametersRemainReadable() {
        val r=RuleDefinition(hook=null,parameters=mapOf("legacy" to "hello"),commandParameters=mapOf("counter" to VariableValue("9",type=VariableType.INT64),"object" to VariableValue(type=VariableType.OBJECT,isSet=true)))
        val share=CommandTransfer.parse(CommandTransfer.export(listOf(r))).rules.single()
        assertEquals("hello",share.parameters["legacy"]);assertEquals("9",share.commandParameters.getValue("counter").scalar);assertFalse(share.commandParameters.getValue("object").isSet)
        assertFalse(r.duplicate().commandParameters.getValue("object").isSet)
    }
    @Test fun catalogHasBothScopesAndTypeCorrectActionConditionPositions() {
        assertEquals(18+DictionaryCapabilities.providers.size,VariableCapabilities.definitions.size)
        VariableCapabilities.definitions.forEach(CapabilityRules::validate)
        assertThrows(IllegalArgumentException::class.java){Wire.validateRule(RuleDefinition(actions=listOf(ScriptNode(provider="variable.global.compare"))))}
    }
}
