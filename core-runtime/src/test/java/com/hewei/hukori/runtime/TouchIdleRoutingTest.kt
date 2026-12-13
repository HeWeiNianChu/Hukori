package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TouchIdleRoutingTest {
    @Test fun onlyTheEligibleRuleAndTriggerCanRunAndOldConfigurationDoesNotMatch() {
        val spec=TriggerSpec(provider=TouchIdleTriggers.ID)
        val router=TriggerRouter()
        val rule=RuleDefinition(id="a",name="a",enabled=true,triggers=listOf(TriggerInstance(id="one",spec=spec),TriggerInstance(id="two",spec=spec)))
        router.replace(listOf(rule,rule.copy(id="b")),1)
        val event=TriggerEvent(provider=TouchIdleTriggers.ID,userId=0,values=mapOf(
            "ruleId" to JsonPrimitive("a"),"triggerId" to JsonPrimitive("two"),
            "subscriptionKey" to JsonPrimitive(router.plan.byKey.getValue(TouchIdleTriggers.ID).single { it.rule.id=="a" && it.trigger.id=="two" }.touchIdleKey),
            "configurationKey" to JsonPrimitive(TouchIdleTriggers.parse(spec).key),
            "idleMillis" to JsonPrimitive(600_000),"thresholdMillis" to JsonPrimitive(600_000)))
        assertEquals(listOf("two"),router.candidates(event).map { it.trigger.id })
        assertTrue(router.candidates(event.copy(values=event.values-"triggerId")).isEmpty())
        val delivery=TriggerDeliveryGate(Any(),{0},{router.plan})
        router.replace(listOf(rule.copy(name="renamed")),2)
        assertTrue(delivery.touchIdle(event,{true}) { view -> assertEquals(listOf("two"),router.candidates(event,view).map { it.trigger.id }) })
        assertFalse(delivery.touchIdle(event,{false}) { fail("Retired source admitted") })
        assertFalse(delivery.touchIdle(event.copy(userId=10),{true}) { fail("Old user admitted") })
        router.replace(listOf(rule.copy(enabled=false)),3)
        router.replace(listOf(rule),4)
        assertTrue(router.candidates(event).isEmpty())
        router.replace(listOf(rule.copy(triggers=listOf(TriggerInstance(id="two",spec=spec.copy(configuration=mapOf("duration" to JsonPrimitive("20"))))))),2)
        assertTrue(router.candidates(event).isEmpty())
        assertEquals(TouchIdleTriggers.MIN_RUNTIME_VERSION,TriggerRuntimeRequirements.minimum(listOf(rule)) { error("no component") })
    }
}
