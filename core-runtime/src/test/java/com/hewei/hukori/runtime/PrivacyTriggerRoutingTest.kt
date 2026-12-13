package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PrivacyTriggerRoutingTest {
    @Test fun packageMatchersOperationsAndEndOnlySubscriptionsReachTheRouter() {
        val spec=TriggerSpec(ApplicationTriggers.PRIVACY,configuration=mapOf("operations" to JsonArray(listOf(JsonPrimitive("CAMERA"))),
            "events" to JsonArray(listOf(JsonPrimitive("STOPPED")))),textMatchers=mapOf("packageName" to TextMatchSpec(listOf("test.app"),TextMatchMode.EXACT)))
        val rule=RuleDefinition(id="privacy",enabled=true,hook=null,triggers=listOf(TriggerInstance(id="a",spec=spec),TriggerInstance(id="b",spec=spec)))
        val router=TriggerRouter();router.replace(listOf(rule),1)
        fun event(operation:String="CAMERA",kind:String="STOPPED",pkg:String="test.app")=TriggerEvent(provider=spec.provider,userId=0,
            values=mapOf("packageName" to JsonPrimitive(pkg),"operation" to JsonPrimitive(operation),"event" to JsonPrimitive(kind)))
        val seen=mutableListOf<List<String>>()
        router.dispatch(event()){_,e->seen+=e.triggerIds}; assertEquals(listOf(listOf("a","b")),seen)
        listOf(event("MICROPHONE"),event(kind="STARTED"),event(pkg="other.app")).forEach {assertTrue(router.candidates(it).isEmpty())}
        router.replace(listOf(rule.copy(enabled=false)),2)
        assertFalse(ApplicationTriggers.PRIVACY in router.plan.providers)
    }
}
