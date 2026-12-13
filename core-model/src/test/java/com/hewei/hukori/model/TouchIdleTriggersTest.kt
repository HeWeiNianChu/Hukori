package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TouchIdleTriggersTest {
    private fun spec(vararg fields:Pair<String,String>) = TriggerSpec(provider=TouchIdleTriggers.ID,
        configuration=fields.associate { it.first to JsonPrimitive(it.second) })
    @Test fun defaultsAndDurationBoundsAreSharedByValidationAndRuntime() {
        assertEquals(TouchIdleTriggerSpec(),TouchIdleTriggers.parse(spec()))
        assertEquals(3_600_000L,TouchIdleTriggers.parse(spec("duration" to "1","unit" to "HOURS")).thresholdMillis)
        for(value in listOf("","0","-1","1.5","999999999999999999999"))
            assertThrows(IllegalArgumentException::class.java) { TouchIdleTriggers.parse(spec("duration" to value)) }
        assertEquals(31_536_000_000L,TouchIdleTriggers.parse(spec("duration" to "8760","unit" to "HOURS")).thresholdMillis)
        assertThrows(IllegalArgumentException::class.java) { TouchIdleTriggers.parse(spec("duration" to "8761","unit" to "HOURS")) }
        assertThrows(IllegalArgumentException::class.java) { TouchIdleTriggers.parse(spec("scope" to "SELECTED")) }
        assertThrows(IllegalArgumentException::class.java) { TouchIdleTriggers.parse(spec("scope" to "SELECTED","displayIds" to "2")) }
        assertThrows(IllegalArgumentException::class.java) { TouchIdleTriggers.parse(spec("source" to "RAW_DEVICE")) }
    }
    @Test fun templatesAndPhysicalIdsRetainTheNormalContract() {
        TouchIdleTriggers.validate(spec("duration" to "{{duration}}"),template=true)
        val source=spec("scope" to "SELECTED","displayIds" to "physical:2,physical:1,physical:2")
        assertEquals(setOf("physical:1","physical:2"),TouchIdleTriggers.parse(source).displays.ids)
        val json=Json.encodeToString(TriggerSpec.serializer(),source)
        assertEquals(source,Json.decodeFromString(TriggerSpec.serializer(),json))
        assertTrue(TouchIdleTriggers.ID in Providers.triggers)
        assertEquals("builtin.trigger.touch.idle",TouchIdleTriggers.definition.id)
    }
    @Test fun matchingRequiresValidConfigurationAndReachedDuration() {
        val spec=spec("duration" to "1","unit" to "SECONDS")
        val values=mapOf("configurationKey" to JsonPrimitive(TouchIdleTriggers.parse(spec).key),
            "thresholdMillis" to JsonPrimitive(1000),"idleMillis" to JsonPrimitive(1000))
        val event=TriggerEvent(provider=TouchIdleTriggers.ID,userId=0,values=values)
        assertTrue(TouchIdleTriggers.matches(spec,event))
        assertFalse(TouchIdleTriggers.matches(spec,event.copy(values=values+("idleMillis" to JsonPrimitive(999)))))
        assertFalse(TouchIdleTriggers.matches(spec(),event))
    }
}
