package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TimeToastModelTest {
    @Test fun invalidMinuteAndCountsAreRejectedBeforeScheduling() {
        fun invalid(provider: String, vararg pairs: Pair<String,String>) {
            assertThrows(IllegalArgumentException::class.java) { TimeTriggers.parse(TriggerSpec(provider,configuration=pairs.associate { it.first to JsonPrimitive(it.second) })) }
        }
        invalid(TimeTriggers.AT,"weekdays" to "");invalid(TimeTriggers.AT,"time" to "24:00")
        invalid(TimeTriggers.RANDOM,"start" to "09:00","end" to "09:00")
        invalid(TimeTriggers.RANDOM,"count" to "62");invalid(TimeTriggers.PERIOD,"count" to "0")
        invalid(TimeTriggers.PERIOD,"mode" to "INTERVAL","interval" to "0")
        invalid(TimeTriggers.AT,"weekdays" to "1,1")
    }
    @Test fun allNewProvidersHaveCatalogContextAndRoundtrip() {
        TimeTriggers.definitions.forEach { d ->
            CapabilityRules.validate(d)
            val rule=RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=d.trigger!!)),actions=listOf(ScriptNode(provider=ToastCapability.SHOW,configuration=mapOf("message" to JsonPrimitive("你好")))))
            Wire.validateRule(rule)
            assertEquals(rule,Wire.json.decodeFromString<RuleDefinition>(Wire.json.encodeToString(RuleDefinition.serializer(),rule)))
            assertEquals(18,TriggerRuntimeRequirements.minimum(listOf(rule)){error("no component")})
            assertTrue(NodeContextRegistry.eventFields(d.trigger.provider).any { it.key=="scheduledAt" && it.type=="Long" })
        }
        CapabilityRules.validate(ToastCapability.definition)
        val toast=RuleDefinition(hook=null,actions=listOf(ToastCapability.definition.script!!))
        assertEquals(18,TriggerRuntimeRequirements.minimum(listOf(toast)){error("no component")})
    }
    @Test fun parameterTemplatesValidateAfterBindingWithoutInventingWindowBounds() {
        val template=TriggerSpec(TimeTriggers.RANDOM,configuration=mapOf("start" to JsonPrimitive("{{begin}}"),"end" to JsonPrimitive("09:00"),"count" to JsonPrimitive("{{times}}")))
        TimeTriggers.validate(template,template=true)
        val bound=CapabilityRules.bind(template,mapOf("begin" to JsonPrimitive("08:00"),"times" to JsonPrimitive("2")))
        assertEquals(2,TimeTriggers.parse(bound).count)
        assertThrows(IllegalArgumentException::class.java) { CapabilityRules.bind(template,mapOf("begin" to JsonPrimitive("09:00"),"times" to JsonPrimitive("2"))) }
    }
    @Test fun toastDurationsAndAttributionAreFinite() {
        for(source in ToastCapability.sources.keys) for(duration in ToastCapability.durations.keys) {
            val node=ScriptNode(provider=ToastCapability.SHOW,configuration=mapOf("source" to JsonPrimitive(source),"duration" to JsonPrimitive(duration),"message" to JsonPrimitive("测试")))
            assertEquals(ToastConfiguration(source,"测试",duration),ToastCapability.parse(node))
        }
        assertThrows(IllegalArgumentException::class.java) { ToastCapability.parse(ScriptNode(provider=ToastCapability.SHOW,configuration=mapOf("duration" to JsonPrimitive("5000")))) }
        assertThrows(IllegalArgumentException::class.java) { Wire.validateRule(RuleDefinition(hook=null,conditions=listOf(ToastCapability.definition.script!!))) }
    }
}
