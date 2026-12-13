package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenshotTriggersTest {
    private val spec = TriggerSpec(ScreenshotTriggers.ID)
    @Test fun defaultsComponentsAndShareKeepBothStagesAndApplicationFilters() {
        CapabilityRules.validate(ScreenshotTriggers.definition)
        assertEquals("SAVED", ScreenshotTriggers.stage(spec))
        val triggers = ScreenshotTriggers.stages.keys.map { stage -> TriggerInstance(spec = spec.copy(configuration = mapOf(
            "stage" to JsonPrimitive(stage), "apps" to JsonArray(listOf(JsonPrimitive("com.example.target"))))), contextKeyOverrides = mapOf("screenshotUri" to "picture")) }
        val rule = RuleDefinition(hook = null, enabled = true, triggers = triggers, actions = listOf(ScriptNode(source = "1")))
        val decoded = CommandTransfer.parse(CommandTransfer.export(listOf(rule))).rules.single()
        assertEquals(triggers.map { it.spec }, decoded.triggers!!.map { it.spec })
        assertEquals(triggers.map { it.contextKeyOverrides }, decoded.triggers!!.map { it.contextKeyOverrides })
        assertEquals(ScreenshotTriggers.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(rule)) { error("direct") })
        val component = RuleDefinition(hook = null, triggers = listOf(TriggerInstance(component = CapabilityRef(ScreenshotTriggers.definition.id, 1))))
        assertEquals(ScreenshotTriggers.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(component)) { ScreenshotTriggers.definition })
    }
    @Test fun invalidConfigurationIsRejectedWithoutAffectingOldProviderRequirements() {
        listOf(mapOf("stage" to JsonPrimitive("AFTER")), mapOf("stage" to JsonPrimitive(1)),
            mapOf("apps" to JsonPrimitive("com.example")), mapOf("apps" to JsonArray(listOf(JsonPrimitive("bad package")))),
            mapOf("apps" to JsonArray(listOf(JsonPrimitive("a.b"), JsonPrimitive("a.b")))), mapOf("poll" to JsonPrimitive(true)))
            .forEach { assertThrows(IllegalArgumentException::class.java) { CapabilityRules.validateTrigger(spec.copy(configuration = it)) } }
        assertEquals(12, TriggerRuntimeRequirements.minimum(listOf(RuleDefinition(hook = null, triggers = listOf(TriggerInstance(spec = TriggerSpec(ScreenTriggers.STATE)))))) { error("direct") })
    }
    @Test fun unknownApplicationNeverMatchesSelectedApplications() {
        val selected = spec.copy(configuration = mapOf("apps" to JsonArray(listOf(JsonPrimitive("com.example.target")))))
        fun event(pkg: JsonElement) = TriggerEvent(provider = ScreenshotTriggers.ID, userId = 0, values = mapOf("stage" to JsonPrimitive("SAVED"), "packageName" to pkg))
        assertTrue(ScreenshotTriggers.matches(spec, event(JsonNull)))
        assertFalse(ScreenshotTriggers.matches(selected, event(JsonNull)))
        assertTrue(ScreenshotTriggers.matches(selected, event(JsonPrimitive("com.example.target"))))
        assertFalse(ScreenshotTriggers.matches(selected, event(JsonPrimitive("com.android.systemui"))))
    }
    @Test fun peerPayloadRejectsWrongStageUriTypesAndInjectedProducerIds() {
        val requested = TriggerEvent(provider = ScreenshotTriggers.ID, userId = 0, values = mapOf("stage" to JsonPrimitive("REQUESTED"), "screenshotType" to JsonPrimitive("FULL")))
        assertTrue(ScreenshotTriggers.validEvent(requested))
        assertFalse(ScreenshotTriggers.validEvent(requested.copy(values = requested.values + ("screenshotUri" to JsonPrimitive("content://media/1")))))
        val saved = requested.copy(values = requested.values + mapOf("stage" to JsonPrimitive("SAVED"), "screenshotUri" to JsonPrimitive("content://media/1")))
        assertTrue(ScreenshotTriggers.validEvent(saved))
        assertFalse(ScreenshotTriggers.validEvent(saved.copy(triggerIds = listOf("another-rule"))))
        assertFalse(ScreenshotTriggers.validEvent(saved.copy(values = saved.values + ("width" to JsonPrimitive("1080")))))
        assertFalse(ScreenshotTriggers.validEvent(saved.copy(values = saved.values + ("screenshotUri" to JsonPrimitive("file:///private/path")))))
        assertFalse(ScreenshotTriggers.validEvent(saved.copy(values = saved.values + ("script" to JsonPrimitive("1")))))
    }
    @Test fun sourceFieldsExposeRealNullableTypesAndAppPickerMatching() {
        val fields = NodeContextRegistry.eventFields(ScreenshotTriggers.ID).associateBy { it.key }
        assertTrue(fields.getValue("screenshotUri").nullable)
        assertEquals("Integer", fields.getValue("width").type)
        assertEquals("Long", fields.getValue("captureTime").type)
        assertEquals(listOf("packageName"), TriggerTextMatching.fields(ScreenshotTriggers.ID).map { it.key })
    }
}
