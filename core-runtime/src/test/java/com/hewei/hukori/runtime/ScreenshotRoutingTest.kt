package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenshotRoutingTest {
    @Test fun realRouterKeepsStagesAppMatcherAndProducerRenamingSeparate() {
        val saved = TriggerSpec(ScreenshotTriggers.ID, textMatchers = mapOf("packageName" to TextMatchSpec(listOf("com.example"), TextMatchMode.EXACT)))
        val rule = RuleDefinition(id = "shot", hook = null, enabled = true, triggers = listOf(
            TriggerInstance(id = "save-a", spec = saved, contextKeyOverrides = mapOf("screenshotUri" to "picture")),
            TriggerInstance(id = "save-b", spec = saved, contextKeyOverrides = mapOf("screenshotUri" to "picture")),
            TriggerInstance(id = "request", spec = saved.copy(configuration = mapOf("stage" to JsonPrimitive("REQUESTED"))))))
        val router = TriggerRouter(); router.replace(listOf(rule), 4)
        val event = TriggerEvent(provider = ScreenshotTriggers.ID, userId = 0, values = mapOf("stage" to JsonPrimitive("SAVED"),
            "screenshotType" to JsonPrimitive("LONG"), "packageName" to JsonPrimitive("com.example"), "screenshotUri" to JsonPrimitive("content://media/7"), "width" to JsonPrimitive(1080)))
        var runs = 0
        router.dispatch(event) { selected, captured ->
            runs++; assertEquals(listOf("save-a", "save-b"), captured.triggerIds)
            val bound = EventContextBindings.forExecution(selected, captured, EventContextBindings.from(captured))
            assertEquals("content://media/7", bound["picture"]); assertFalse(bound.containsKey("screenshotUri")); assertEquals(1080L, (bound["width"] as Number).toLong())
        }
        assertEquals(1, runs)
        assertTrue(router.candidates(event.copy(values = event.values + ("packageName" to JsonNull))).isEmpty())
        val gate = TriggerDeliveryGate(Any(), { 0 }, { router.plan })
        assertFalse(gate.deliver(event, 3) { fail("old plan") })
        assertFalse(gate.deliver(event.copy(userId = 10), 4) { fail("old user") })
    }
    @Test fun nativePeerWhitelistPreservesAuthenticationAndRejectsForgedProviders() {
        val authentication = TriggerEvent(provider = Providers.AUTHENTICATION, userId = 0, values = mapOf("method" to JsonPrimitive("PIN"), "result" to JsonPrimitive("SUCCESS")))
        assertTrue(SystemUiNativeEvents.validPayload(authentication))
        assertFalse(SystemUiNativeEvents.validPayload(authentication.copy(provider = Providers.BROADCAST)))
        assertFalse(SystemUiNativeEvents.validPayload(authentication.copy(values = authentication.values + ("method" to JsonPrimitive("FINGERPRINT")))))
        assertFalse(SystemUiNativeEvents.validPayload(authentication.copy(triggerIds = listOf("foreign"))))
        assertEquals(setOf(Providers.AUTHENTICATION, ScreenshotTriggers.ID), SystemUiNativeEvents.providers)
    }
}
