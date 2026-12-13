package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

class CapabilityExecutionTest {
    private fun await(engine:RuleEngine,id:String):ExecutionRecord {
        val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10)
        while(true){val record=engine.executionRecords(listOf(id)).single();if(record.status!=RunStatus.RUNNING)return record
            check(System.nanoTime()<until){"execution timeout"};Thread.sleep(5)}
    }
    @Test fun javascriptAndMvelUseTypedParametersAndEventWithoutSourceSubstitution() {
        for(language in listOf(Language.JS,Language.MVEL)) RuleEngine("parameter-test").use { engine ->
            val definition=CapabilityDefinition(id="typed",parameters=listOf(ParameterField("value","值",ParameterType.INTEGER,true)),script=ScriptNode(language=language,source="hukori.params.get('value') + 1"))
            val raw=RuleDefinition(hook=null,actions=listOf(ScriptNode(component=CapabilityRef("typed",1,mapOf("value" to JsonPrimitive(41))))))
            val rule=CapabilityRules.resolve(raw){definition}
            engine.prepareRule(rule)
            val event=TriggerEvent(provider=Providers.AUTHENTICATION,userId=0,values=mapOf("method" to JsonPrimitive("PIN")))
            val record=await(engine,engine.run(rule,mapOf("__hukori_event" to mapOf("provider" to Providers.AUTHENTICATION),"__hukori_event_json" to Wire.json.encodeToString(event)),triggerEvent=event))
            assertEquals(record.error,RunStatus.SUCCESS,record.status)
            assertTrue(record.steps.single().output.values.any{it=="42"||it=="42.0"})
            assertEquals("typed",record.steps.single().componentId)
            assertEquals(event,record.triggerEvent);assertNotNull(record.queueDurationNs)
        }
    }
    @Test fun shellArgumentsAreQuotedAndDoNotLeakIntoNextInvocation() {
        RuleEngine("shell-parameters").use { engine ->
            val payload="' \$(printf compromised) `printf also` ; \"quote\""
            val node=ScriptNode(language=Language.SHELL,source="printf '%s' \"\$HUKORI_PARAMS_JSON\"",boundParameters=mapOf("value" to JsonPrimitive(payload)))
            val rule=RuleDefinition(hook=null,actions=listOf(node))
            val record=await(engine,engine.run(rule));assertEquals(record.error,RunStatus.SUCCESS,record.status)
            assertEquals(JsonObject(node.boundParameters).toString(),record.steps.single().output["shellOut"])
            val next=rule.copy(id="next",actions=listOf(node.copy(boundParameters=emptyMap(),source="printf '%s' \"\${HUKORI_PARAMS_JSON-unset}\"")))
            assertEquals("unset",await(engine,engine.run(next)).steps.single().output["shellOut"])
        }
    }
    @Test fun nativeHandlerRegistersWithoutChangingLanguageOrEngineSwitches() {
        RuleEngine("native-test",configureHandlers={handlers->handlers.register("test.native",ActionHandler{n,_,_->n.configuration["answer"]!!.jsonPrimitive.int},ConditionHandler{it==42})}).use { engine ->
            val node=ScriptNode(provider="test.native",configuration=mapOf("answer" to JsonPrimitive(42)))
            val rule=RuleDefinition(hook=null,conditions=listOf(node),actions=listOf(node.copy(id="action")))
            engine.prepareRule(rule);val record=await(engine,engine.run(rule))
            assertEquals(record.error,RunStatus.SUCCESS,record.status);assertEquals("42",record.steps.last().output["result"])
        }
    }
}
