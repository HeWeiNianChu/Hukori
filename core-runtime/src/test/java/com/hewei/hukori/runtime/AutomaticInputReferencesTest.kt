package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AutomaticInputReferencesTest {
    private fun action(provider:String,vararg config:Pair<String,JsonElement>)=ScriptNode(provider=provider,configuration=mapOf(*config))
    private fun execute(host:LocalRuntimeHost,rule:RuleDefinition):ExecutionRecord {
        val done=CountDownLatch(1);var result:ExecutionRecord?=null
        RuleEngine("input-references",host=host,changed={if(it.status!=RunStatus.RUNNING){result=it;done.countDown()}}).use {
            it.prepareRule(rule);it.run(rule);assertTrue(done.await(10,TimeUnit.SECONDS))
        }
        return requireNotNull(result)
    }
    @Test fun existingNodesAutomaticallyReadLatestValuesAndOnlyTheirOwnParameters() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            val r=host.variables
            r.create(r.global,"source",VariableKind.INT,9L)
            r.create(r.global,"out",VariableKind.STRING,"")
            r.create(r.command(RuleDefinition(id="other",hook=null)),"private",VariableKind.STRING,"leak")
            val rule=RuleDefinition(id="own",hook=null,commandParameters=mapOf("own" to VariableValue("yes")),actions=listOf(
                action("variable.global.set","name" to JsonPrimitive("out"),"source" to JsonPrimitive("literal"),"value" to JsonPrimitive("globalVarOf\$source / argOf\$own / argOf\$private"))
            ))
            assertEquals(RunStatus.SUCCESS,execute(host,rule).status)
            assertEquals("9 / yes / argOf\$private",r.cell(r.global,"out")!!.value)
            r.set(r.global,"source",10L)
            assertEquals(RunStatus.SUCCESS,execute(host,rule).status)
            assertEquals("10 / yes / argOf\$private",r.cell(r.global,"out")!!.value)
        }
    }
    @Test fun contextReferencesPreserveObjectsAndDictionaryValues() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            val r=host.variables;val instance=Any()
            r.create(r.global,"object",VariableKind.OBJECT,instance)
            r.create(r.global,"target",VariableKind.OBJECT)
            val rule=RuleDefinition(id="typed",hook=null,actions=listOf(
                action("variable.global.read","name" to JsonPrimitive("object")).copy(outputKey="actual"),
                action("variable.global.set","name" to JsonPrimitive("target"),"source" to JsonPrimitive("context"),"value" to JsonPrimitive("actual")),
                action("dictionary.command.create","name" to JsonPrimitive("dict"),"value" to JsonPrimitive("{\"count\":3}")),
                action("dictionary.command.get","name" to JsonPrimitive("dict")).copy(outputKey="payload"),
                action("dictionary.global.create","name" to JsonPrimitive("copy"),"value" to JsonPrimitive("{payload}"))
            ))
            val result=execute(host,rule);assertEquals(result.error,RunStatus.SUCCESS,result.status)
            assertSame(instance,r.cell(r.global,"target")!!.value)
            assertEquals(3L,r.dictionaryEntry(r.global,"copy","count")?.let(DictionaryValues::decode))
            r.delete(r.global,"object");r.delete(r.global,"target");assertTrue(r.awaitCleanup())
        }
    }
    @Test fun oldBroadcastActionReferencesAreIndexedAfterNormalization() {
        val router=TriggerRouter()
        val rule=RuleDefinition(enabled=true,hook=null,commandParameters=mapOf("action" to VariableValue("owned.ACTION")),
            triggers=listOf(TriggerInstance(spec=TriggerSpec(Providers.BROADCAST,broadcast=BroadcastSpec(actions=setOf("argOf\$action"))))))
        router.replace(listOf(rule),1)
        assertEquals(1,router.candidates(TriggerEvent(userId=0,provider=Providers.BROADCAST,values=mapOf("action" to JsonPrimitive("owned.ACTION")))).size)
        assertEquals(0,router.candidates(TriggerEvent(userId=0,provider=Providers.BROADCAST,values=mapOf("action" to JsonPrimitive("other.ACTION")))).size)
    }
    @Test fun shellReceivesResolvedTypedParametersAndRejectsObjects() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            host.variables.create(host.variables.global,"count",VariableKind.INT,12L)
            val node=ScriptNode(language=Language.SHELL,source="printf '%s' \"\$HUKORI_PARAMS_JSON\"",boundParameters=mapOf("count" to JsonPrimitive("globalVarOf\$count")))
            val result=execute(host,RuleDefinition(hook=null,actions=listOf(node)))
            assertEquals(result.error,RunStatus.SUCCESS,result.status)
            assertEquals(JsonObject(mapOf("count" to JsonPrimitive(12))).toString(),result.steps.single().output["shellOut"])
            host.variables.create(host.variables.global,"object",VariableKind.OBJECT,Any())
            val failed=execute(host,RuleDefinition(hook=null,actions=listOf(node.copy(boundParameters=mapOf("object" to JsonPrimitive("globalVarOf\$object"))))))
            assertEquals(RunStatus.FAILED,failed.status)
            assertTrue(failed.error.orEmpty().contains("活对象"))
            host.variables.delete(host.variables.global,"object");host.variables.awaitCleanup()
        }
        assertEquals("{\"decimal\":1.5,\"flag\":true}",ShellInputParameters.encode(mapOf("decimal" to 1.5,"flag" to true)))
        val cycle=mutableMapOf<String,Any?>();cycle["self"]=cycle
        assertThrows(IllegalStateException::class.java){ShellInputParameters.encode(cycle)}
    }
    @Test fun missingContextInOldTextConfigurationRemainsText() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
            host.variables.create(host.variables.global,"out",VariableKind.STRING,"")
            val result=execute(host,RuleDefinition(hook=null,actions=listOf(action("variable.global.set","name" to JsonPrimitive("out"),"source" to JsonPrimitive("context"),"value" to JsonPrimitive("missing")))))
            assertEquals(result.error,RunStatus.SUCCESS,result.status)
            assertEquals("{missing}",host.variables.cell(host.variables.global,"out")!!.value)
        }
    }
}
