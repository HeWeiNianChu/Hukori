package com.hewei.hukori.store
import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
class ContextNamesCodecTest {
    @Test fun binaryJsonAndShareRoundTripMappingsAndOldRulesStayOnOldSchema() {
        val rule=RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=TriggerSpec(ApplicationTriggers.PROCESS),contextKeyOverrides=mapOf("packageName" to "appPackage"))),
            actions=listOf(ScriptNode(language=Language.SHELL,source="printf ok",contextKeyOverrides=mapOf("shellCode" to "exitCode"))))
        val encoded=RuleCodec.encode(rule)
        assertEquals(5,encoded.schema);assertEquals(rule,RuleCodec.decode(encoded))
        assertEquals(rule,Wire.json.decodeFromString<RuleDefinition>(Wire.json.encodeToString(rule)))
        val share=CommandTransfer.parse(CommandTransfer.export(listOf(rule)))
        assertTrue(share.canImport);assertEquals(rule,share.rules.single())
        val legacy=RuleDefinition(hook=null,actions=listOf(ScriptNode(source="1")))
        assertEquals(1,RuleCodec.encode(legacy).schema);assertEquals(legacy,RuleCodec.decode(RuleCodec.encode(legacy)))
    }
}
