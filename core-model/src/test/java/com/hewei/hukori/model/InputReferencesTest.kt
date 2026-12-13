package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class InputReferencesTest {
    private fun source(context:Map<String,Any?> = emptyMap(),globals:Map<String,Any?> = emptyMap(),parameters:Map<String,Any?> = emptyMap()) = object:InputReferences.Source {
        fun values(kind:InputReferences.Kind)=when(kind){InputReferences.Kind.CONTEXT->context;InputReferences.Kind.GLOBAL->globals;InputReferences.Kind.PARAMETER->parameters;else->emptyMap()}
        override fun names(kind:InputReferences.Kind)=values(kind).keys
        override fun get(kind:InputReferences.Kind,name:String)=values(kind).let { if(it.containsKey(name))InputReferences.Value(it[name])else null }
    }
    @Test fun exactValuesKeepIdentityAndTypeAndUnknownTokensStayLiteral() {
        val instance=Any();val list=listOf(1L,2L)
        val s=source(mapOf("对象" to instance,"items" to list,"nothing" to null),mapOf("计数" to 7L),mapOf("计数" to false))
        assertSame(instance,InputReferences.resolve("{对象}",s).value)
        assertSame(list,InputReferences.resolve("{items}",s).value)
        assertTrue(InputReferences.resolve("{nothing}",s).wholeReference)
        assertNull(InputReferences.resolve("{nothing}",s).value)
        assertEquals(7L,InputReferences.resolve("globalVarOf\$计数",s).value)
        assertEquals(false,InputReferences.resolve("argOf\$计数",s).value)
        assertEquals("globalVarOf$"+"missingfalse",InputReferences.resolve("globalVarOf\$missingargOf\$计数",s).value)
        assertEquals("7false",InputReferences.resolve("globalVarOf\$计数argOf\$计数",s).value)
        assertEquals("{missing} globalVarOf\$missing argOf\$missing",InputReferences.resolve("{missing} globalVarOf\$missing argOf\$missing",s).value)
    }
    @Test fun expansionIsOnePassAndNamesCannotCaptureUnknownLongerNames() {
        val s=source(mapOf("x" to "globalVarOf\$n"),mapOf("n" to 3,"中文 名称" to "hello","a.b" to 4))
        assertEquals("globalVarOf\$n",InputReferences.resolve("{x}",s).value)
        assertEquals("globalVarOf\$notFound",InputReferences.resolve("globalVarOf\$notFound",s).value)
        assertEquals("value=3",InputReferences.resolve("value=globalVarOf\$n",s).value)
        assertEquals("hello",InputReferences.resolve("globalVarOf\$中文 名称",s).value)
        assertEquals(4,InputReferences.resolve("globalVarOf\$a.b",s).value)
        assertEquals("{{x}}",InputReferences.resolve("{{x}}",s).value)
    }
    @Test fun mixedCyclicContextFailsWithoutRecursionOverflowAndWholeValueKeepsIdentity() {
        val cycle=mutableListOf<Any?>();cycle.add(cycle)
        val values=source(mapOf("cycle" to cycle))
        assertSame(cycle,InputReferences.resolve("{cycle}",values).value)
        assertThrows(IllegalArgumentException::class.java){InputReferences.resolve("prefix {cycle}",values)}
    }
    @Test fun oldSourcesNormalizeWithoutChangingDeviceSourceOrUnrelatedData() {
        val raw=mapOf("source" to JsonPrimitive("context"),"value" to JsonPrimitive("payload"),"legacy" to JsonPrimitive(true))
        val normalized=InputReferences.normalize("variable.global.set",raw)
        assertEquals(JsonPrimitive("{payload}"),normalized["value"]);assertFalse("source" in normalized)
        assertEquals(JsonPrimitive(true),normalized["legacy"])
        assertEquals(normalized,InputReferences.normalize("variable.global.set",normalized))
        assertEquals(raw,InputReferences.normalize(DeviceCapabilities.TOUCH_READ,raw))
        val unknown=InputReferences.normalize("dictionary.command.setEntry",mapOf("source" to JsonPrimitive("literal"),"value" to JsonPrimitive("argOf\$missing")))
        assertEquals(JsonPrimitive("argOf\$missing"),unknown["value"])
    }
    @Test fun triggerMatchesResolveAgainstCurrentEventAndParameters() {
        val spec=TriggerSpec(ApplicationTriggers.NOTIFICATION,textMatchers=mapOf("text" to TextMatchSpec(listOf("{title}"),TextMatchMode.EXACT)))
        val match=TriggerTextMatching.prepare(spec) { event -> source(event.values.mapValues { CapabilityRules.plain(it.value) }) }
        assertTrue(match(TriggerEvent(userId=0,provider=spec.provider,values=mapOf("title" to JsonPrimitive("now"),"text" to JsonPrimitive("now")))))
        assertFalse(match(TriggerEvent(userId=0,provider=spec.provider,values=mapOf("title" to JsonPrimitive("later"),"text" to JsonPrimitive("now")))))
    }
    @Test fun legacyTriggerFieldsMoveToMatchersOnlyWhenTheyContainReferences() {
        val old=TriggerSpec(Providers.BROADCAST,broadcast=BroadcastSpec(actions=setOf("argOf\$action"),senderPackage="literal.pkg"))
        val normalized=InputReferences.normalize(old)
        assertTrue(normalized.broadcast.actions.isEmpty())
        assertEquals("literal.pkg",normalized.broadcast.senderPackage)
        assertEquals(listOf("argOf\$action"),normalized.textMatchers.getValue("action").patterns)
        assertEquals(normalized,InputReferences.normalize(normalized))
    }
    @Test fun runtimeGuardCoversLegacySourcesComponentArgumentsAndTriggerPatterns() {
        val plain=RuleDefinition(hook=null,actions=listOf(ScriptNode(provider="variable.global.set",configuration=mapOf("name" to JsonPrimitive("out"),"value" to JsonPrimitive("text")))))
        assertFalse(InputReferences.requiredBy(plain){error("direct")})
        assertFalse(InputReferences.requiredBy(plain.copy(actions=plain.actions.map{it.copy(configuration=it.configuration+("value" to JsonPrimitive("{\"v\":1}")))})){error("direct")})
        assertFalse(InputReferences.requiredBy(RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=TriggerSpec(ApplicationTriggers.NOTIFICATION,textMatchers=mapOf("text" to TextMatchSpec(listOf("[a-z]{2}"),TextMatchMode.REGEX_FULL))))))){error("direct")})
        assertTrue(InputReferences.requiredBy(plain.copy(actions=plain.actions.map{it.copy(configuration=it.configuration+mapOf("source" to JsonPrimitive("context")))})){error("direct")})
        val component=CapabilityDefinition(id="custom.input",parameters=listOf(ParameterField("body","内容")),script=ScriptNode(source="true"))
        val rule=RuleDefinition(hook=null,actions=listOf(ScriptNode(component=CapabilityRef(component.id,1,mapOf("body" to JsonPrimitive("argOf\$own"))))))
        assertTrue(InputReferences.requiredBy(rule){component})
        assertTrue(InputReferences.requiredBy(RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=TriggerSpec(Providers.BROADCAST,broadcast=BroadcastSpec(actions=setOf("argOf\$action"))))))){error("direct")})
    }
    @Test fun malformedJsonAndRegexCountsDoNotBypassLiteralValidation() {
        assertFalse(InputReferences.mayDeferValidation("{\"broken\":}"))
        assertFalse(InputReferences.mayDeferValidation("[a{2}"))
        assertFalse(InputReferences.mayDeferValidation("{{template}}"))
        assertTrue(InputReferences.mayDeferValidation("{上下文 内容}"))
        assertTrue(InputReferences.mayDeferValidation("{\"value\":\"{title}\"}"))
        assertThrows(IllegalArgumentException::class.java) {
            DictionaryCapabilities.validate(ScriptNode(provider="dictionary.global.create",configuration=mapOf("name" to JsonPrimitive("test"),"value" to JsonPrimitive("{\"broken\":}"))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            TriggerTextMatching.validate(TriggerSpec(ApplicationTriggers.NOTIFICATION,textMatchers=mapOf("text" to TextMatchSpec(listOf("[a{2}"),TextMatchMode.REGEX_FULL))))
        }
    }
    @Test fun everyVariableDefinitionRemovesTheSelectorAndHasASemanticIcon() {
        for(d in VariableCapabilities.definitions) {
            assertFalse(d.id,d.parameters.any { it.key=="source" })
            assertNotEquals(d.id,"material:Code",d.icon)
        }
    }
}
