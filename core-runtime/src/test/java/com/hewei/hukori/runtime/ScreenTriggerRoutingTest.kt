package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenTriggerRoutingTest {
    @Test fun targetedDurationDoesNotBackfillOtherRulesAndDeduplicatesMatchingTriggers() {
        val router = TriggerRouter()
        val spec = TriggerSpec(ScreenTriggers.DURATION)
        fun rule(id: String) = RuleDefinition(id = id, enabled = true, hook = null, triggers = listOf(TriggerInstance(id = "a", spec = spec), TriggerInstance(id = "b", spec = spec)))
        router.replace(listOf(rule("ready"), rule("late")), 1)
        val event = TriggerEvent(provider = ScreenTriggers.DURATION, userId = 0, values = mapOf(
            "ruleId" to JsonPrimitive("ready"), "eligibleTriggerIds" to JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))),
            "mode" to JsonPrimitive("CONTINUOUS"), "thresholdMillis" to JsonPrimitive(60_000)))
        val seen = arrayListOf<Pair<String, List<String>>>()
        router.dispatch(event) { rule, value -> seen += rule.id to value.triggerIds }
        assertEquals(listOf("ready" to listOf("a", "b")), seen)
        router.replace(listOf(rule("ready").copy(enabled = false), rule("late")), 2)
        assertTrue(router.candidates(event).isEmpty())
    }
    @Test fun durationWithoutSchedulerOwnershipCannotRunRules() {
        val router = TriggerRouter(); router.replace(listOf(RuleDefinition(enabled = true, hook = null,
            triggers = listOf(TriggerInstance(spec = TriggerSpec(ScreenTriggers.DURATION))))), 1)
        val event = TriggerEvent(provider = ScreenTriggers.DURATION, userId = 0, values = mapOf("mode" to JsonPrimitive("CONTINUOUS"), "thresholdMillis" to JsonPrimitive(60_000)))
        assertTrue(router.candidates(event).isEmpty())
    }
}
