package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class VariableCapabilitiesTest {
    private fun node(scope:String,operation:String,vararg values:Pair<String,JsonElement>)=ScriptNode(provider="variable.$scope.$operation",configuration=mapOf(*values))
    private fun run(host:LocalRuntimeHost,rule:RuleDefinition):ExecutionRecord {
        var record:ExecutionRecord?=null;val done=CountDownLatch(1)
        RuleEngine("variables-test",host=host,changed={if(it.status!=RunStatus.RUNNING){record=it;done.countDown()}}).use{engine->
            engine.prepareRule(rule);engine.run(rule);assertTrue(done.await(10,TimeUnit.SECONDS))
        };return record!!
    }
    @Test fun nativeCreateReadCompareAndListUseSameAuthorityAsScripts() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            val result=run(host,RuleDefinition(id="native",hook=null,actions=listOf(
                node("command","create","name" to JsonPrimitive("count"),"type" to JsonPrimitive("Int"),"hasValue" to JsonPrimitive(true),"value" to JsonPrimitive("9007199254740993")),
                node("command","update","name" to JsonPrimitive("count"),"operation" to JsonPrimitive("Plus1")),
                ScriptNode(source="String(hukori.getCommandParam('count'))",outputKey="answer"),
                node("command","read","name" to JsonPrimitive("count")),
                node("command","names")
            )))
            assertEquals(result.error,RunStatus.SUCCESS,result.status);assertEquals("9007199254740994",result.steps[2].output["answer"])
            assertEquals(9007199254740994L,host.variables.cell(host.variables.space("native"),"count")!!.value)
            val condition=run(host,RuleDefinition(id="native",hook=null,conditions=listOf(node("command","compare","name" to JsonPrimitive("count"),"operation" to JsonPrimitive("GreaterThan"),"value" to JsonPrimitive("9007199254740993"))),actions=listOf(ScriptNode(source="true"))))
            assertEquals(condition.error,RunStatus.SUCCESS,condition.status)
        }
    }
    @Test fun importedShortxOperationsKeepStringConversionsAndListInvert() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            host.update{it.copy(globals=mapOf("list" to VariableValue(items=listOf("a","b"))))}
            val imported=ShortXVariableImport.node(buildJsonObject{put("@type","type.googleapis.com/WriteGlobalVar");put("varName","list");put("op","WriteGlobalVarOp_Invert")},false)
            val r=run(host,RuleDefinition(hook=null,actions=listOf(imported)))
            assertEquals(r.error,RunStatus.SUCCESS,r.status);assertEquals(listOf("b","a"),host.variables.cell(host.variables.global,"list")!!.value)
        }
    }
    @Test fun localCompatibilityIsEphemeralAndDoesNotBecomeCommandParameter() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            val create=ShortXVariableImport.node(buildJsonObject{put("@type","CreateLocalVar");put("localVar",buildJsonObject{
                put("name","temp");put("type",buildJsonObject{put("@type","StringVar")});put("var",buildJsonObject{put("@type","StringVar");put("value","a")})
            })},false)
            val r=run(host,RuleDefinition(id="local",hook=null,actions=listOf(create,ScriptNode(source="hukori.hasCommandParam('temp')"))))
            assertEquals(r.error,RunStatus.SUCCESS,r.status);assertEquals("false",r.steps.last().output["jsRet"])
        }
    }
    @Test fun systemHookMvelReceivesAliasAndOwnsParametersByCommandId() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            val owner=HookOwner("trigger:one",1,HookSpec(mode=HookMode.MUTATE,callbackBudgetMs=0,expressions=listOf(HookExpression("hukori.createCommandParam('value','Int',7L); shortx.getCommandParam('value')","answer"))),commandId="command")
            val space=host.variables.command(RuleDefinition(id="command"));val errors=ArrayList<String>()
            PreparedHookMutation(owner,javaClass.classLoader!!,{_,e->errors+=e.toString()},api={token->HukoriScriptApi(token,{},variables=ScriptVariables(host.variables,space,host),compatibility=ShortXBridge(host){it.id})},user={0}).use{plan->
                val method=String::class.java.getMethod("length")
                val output=plan.evaluate(HukoriHookParam(method,"a",emptyArray(),1,null,false),Any())
                assertTrue(errors.toString(),errors.isEmpty());assertEquals("7",output["answer"])
            }
            assertEquals(7L,host.variables.cell(space,"value")!!.value)
        }
    }
    @Test fun nativeTypedListAppendsScalarAndLegacyLocalAliasesReadLatestValue() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            val write=ShortXVariableImport.node(buildJsonObject{put("@type","WriteLocalVar");put("varName","temp");put("valueAsString","bad")},false)
            val rule=RuleDefinition(id="list-rule",hook=null,locals=mapOf("temp" to VariableValue(items=listOf("7"),type=VariableType.INT64)),actions=listOf(
                node("global","create","name" to JsonPrimitive("ints"),"type" to JsonPrimitive("Int List"),"hasValue" to JsonPrimitive(true),"value" to JsonPrimitive("[1,2]")),
                node("global","update","name" to JsonPrimitive("ints"),"operation" to JsonPrimitive("AppendToLast"),"value" to JsonPrimitive("3")),
                write,ScriptNode(source="String(localVarOf\$temp)")))
            val result=run(host,rule);assertEquals(result.error,RunStatus.SUCCESS,result.status)
            assertEquals(listOf(1L,2L,3L),host.variables.cell(host.variables.global,"ints")!!.value)
            assertEquals("[7]",result.steps.last().output["jsRet"])
        }
    }
    @Test fun everyLegacyWriteNumberHasAnExecutableResult() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            val bridge=ShortXBridge(host){it.id};val r=host.variables
            for(op in 0..15) {
                val scalar=op in listOf(10,11,13,14)
                r.define(r.global,"value",if(scalar)VariableValue("10",type=VariableType.INT64)else VariableValue(items=listOf("a","b")))
                bridge.writeGlobalVarWithOp("value",if(op==15)"0" else if(scalar)"3" else "x",op)
                val actual=bridge.readGlobalVar("value")
                val expected:Any=when(op){0,1->listOf("a","b","x");2->listOf("x","a","b");3->listOf("x");4->listOf("a","b");5->listOf("a");6,15->listOf("b");7->emptyList<String>();8,12->listOf("b","a");9->(actual as List<*>).also{assertEquals(setOf("a","b"),it.toSet())};10->"11";11->"9";13->"13";else->"7"}
                assertEquals("op $op",expected,actual)
            }
        }
    }

    @Test fun unavailableVariableFacadeCannotPreventTheOriginalHookMethod() {
        val owner=HookOwner("a",1,HookSpec(mode=HookMode.MUTATE,callbackBudgetMs=0,expressions=listOf(HookExpression("hukori.getGlobalVar('x')"))))
        val errors=ArrayList<String>();var calls=0
        PreparedHookMutation(owner,javaClass.classLoader!!,{_,e->errors+=e.message.orEmpty()},api={error("scope_retired")},user={0}).use{plan->
            val output=HookMutationCall.invoke(String::class.java.getMethod("length"),"abc",emptyArray(),listOf(plan),emptyList(),Any(),{_,_->},{_,_,_,_,_->}){calls++;3}
            assertEquals(3,output);assertEquals(1,calls);assertEquals(listOf("scope_retired"),errors)
        }
    }
    @Test fun dictionaryNativeActionsAndConditionsShareTypedScriptValues() {
        LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use{host->
            fun dict(op:String,vararg fields:Pair<String,JsonElement>)=ScriptNode(provider="dictionary.command.$op",configuration=mapOf("name" to JsonPrimitive("d"),*fields))
            val result=run(host,RuleDefinition(id="dictionary-native",hook=null,actions=listOf(
                dict("create","value" to JsonPrimitive("{\"large\":9007199254740993}")),
                dict("setEntry","key" to JsonPrimitive("mixed"),"value" to JsonPrimitive("[true,null,{\"n\":7}]")),
                dict("getEntry","key" to JsonPrimitive("large")),
                ScriptNode(source="hukori.getCommandDictionaryValue('d','large')+1n"),
                dict("listKeys"),dict("size"))))
            assertEquals(result.error,RunStatus.SUCCESS,result.status)
            assertEquals("9007199254740994",result.steps[3].output["jsRet"])
            val match=run(host,RuleDefinition(id="dictionary-native",hook=null,conditions=listOf(
                dict("containsKey","key" to JsonPrimitive("mixed")),
                dict("compareEntry","key" to JsonPrimitive("large"),"operation" to JsonPrimitive("GreaterThan"),"value" to JsonPrimitive("9007199254740993"))),actions=listOf(ScriptNode(source="true"))))
            assertEquals(RunStatus.NOT_MATCHED,match.status)
        }
    }

}
