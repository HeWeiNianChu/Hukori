package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ApplicationTriggerRoutingTest {
    @Test fun matchingAppTriggersAreOrDeduplicatedWithinARule() {
        val spec=TriggerSpec(ApplicationTriggers.PROCESS,configuration=mapOf("apps" to JsonArray(listOf(JsonPrimitive("test.app")))))
        val rule=RuleDefinition(id="app",enabled=true,hook=null,triggers=listOf(TriggerInstance(id="a",spec=spec),TriggerInstance(id="b",spec=spec)))
        val router=TriggerRouter();router.replace(listOf(rule),1)
        val event=TriggerEvent(provider=ApplicationTriggers.PROCESS,userId=0,values=mapOf("packageName" to JsonPrimitive("test.app"),"event" to JsonPrimitive("STARTED")))
        val seen=mutableListOf<List<String>>();router.dispatch(event){_,value->seen+=value.triggerIds}
        assertEquals(listOf(listOf("a","b")),seen)
        router.replace(listOf(rule.copy(enabled=false)),2);assertTrue(router.candidates(event).isEmpty())
        assertTrue(router.candidates(event.copy(values=event.values+("packageName" to JsonPrimitive("other.app"))),router.plan).isEmpty())
    }
}
