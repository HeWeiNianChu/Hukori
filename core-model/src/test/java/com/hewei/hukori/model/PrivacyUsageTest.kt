package com.hewei.hukori.model

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class PrivacyUsageTest {
    private fun array(vararg values: String) = JsonArray(values.map(::JsonPrimitive))
    private fun spec(vararg fields: Pair<String, JsonElement>) = TriggerSpec(ApplicationTriggers.PRIVACY, configuration = mapOf(*fields))
    @Test fun defaultsAndTypedContextAreAvailableWithoutExtraConfiguration() {
        val s = spec(); CapabilityRules.validateTrigger(s)
        assertEquals(setOf("LOCATION", "CAMERA", "MICROPHONE"), PrivacyUsage.selected(s))
        assertEquals(setOf("STARTED", "STOPPED"), ApplicationTriggers.selectedEvents(s))
        val fields = NodeContextRegistry.eventFields(s.provider)
        assertEquals("String", fields.single { it.key == "operation" }.type)
        assertEquals("Integer", fields.single { it.key == "uid" }.type)
        assertTrue(ApplicationTriggers.summary(s).contains("麦克风"))
    }
    @Test fun filtersCombineAppOperationAndEdgeAndRejectUnknownEvents() {
        val s = spec("apps" to array("test.app"), "operations" to array("CAMERA"), "events" to array("STOPPED"))
        fun event(op: String = "CAMERA", edge: String = "STOPPED", pkg: String = "test.app") = TriggerEvent(provider=s.provider,userId=0,
            values=mapOf("packageName" to JsonPrimitive(pkg), "event" to JsonPrimitive(edge), "operation" to JsonPrimitive(op)))
        assertTrue(ApplicationTriggers.matches(s, event()))
        assertFalse(ApplicationTriggers.matches(s, event(op="MICROPHONE")))
        assertFalse(ApplicationTriggers.matches(s, event(edge="STARTED")))
        assertFalse(ApplicationTriggers.matches(s, event(pkg="other.app")))
        assertFalse(ApplicationTriggers.matches(spec(), event(op="UNKNOWN")))
    }
    @Test fun malformedOrEmptySelectionsCannotBeSaved() {
        listOf(spec("operations" to array()), spec("operations" to array("CAMERA", "CAMERA")),
            spec("operations" to array("UNKNOWN")), spec("operations" to JsonPrimitive("CAMERA")), spec("events" to array())).forEach {
            assertThrows(IllegalArgumentException::class.java) { CapabilityRules.validateTrigger(it) }
        }
    }
    @Test fun exportImportKeepsSelectionsAndRequiresUpdatedRuntime() {
        val s = spec("operations" to array("MICROPHONE"), "events" to array("STOPPED"), "apps" to array("test.app"))
        val rule = RuleDefinition(hook=null,triggers=listOf(TriggerInstance(spec=s)))
        val parsed = CommandTransfer.parse(CommandTransfer.export(listOf(rule)))
        assertTrue(parsed.issues.toString(), parsed.canImport)
        assertEquals(s, CommandTransfer.materialize(parsed).rules.single().triggerInstances().single().spec)
        assertEquals(PrivacyUsage.MIN_RUNTIME_VERSION, TriggerRuntimeRequirements.minimum(listOf(rule)) { error("direct") })
    }
    @Test fun operationCodesAreProfileBoundAndDoNotIncludePermissionChecksOrPlayback() {
        assertEquals("CAMERA", PrivacyUsage.operation(134,36)); assertNull(PrivacyUsage.operation(134,33))
        assertEquals("MICROPHONE", PrivacyUsage.operation(135,36)); assertEquals("LOCATION", PrivacyUsage.operation(147,36))
        listOf(10,12,28,44,58,90,106,115,120,121,136).forEach { assertNull(PrivacyUsage.operation(it,36)) }
    }
    @org.junit.Test fun actualOperationConstantsIncludeBackportsAndRejectUnknownOrConflictingCodes() {
        val constants = mapOf("OP_COARSE_LOCATION" to 0,"OP_FINE_LOCATION" to 1,"OP_CAMERA" to 26,"OP_RECORD_AUDIO" to 27)
        val map = PrivacyUsage.bindOperations(constants + mapOf("OP_CAMERA_SANDBOXED" to 134,"OP_FINE_LOCATION_SOURCE" to 108,"OP_UNKNOWN" to 999))
        org.junit.Assert.assertEquals("CAMERA",map[134])
        org.junit.Assert.assertEquals("LOCATION",map[108])
        org.junit.Assert.assertNull(map[147]);org.junit.Assert.assertNull(map[999])
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { PrivacyUsage.bindOperations(constants-"OP_CAMERA") }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { PrivacyUsage.bindOperations(constants+mapOf("OP_CAMERA_SANDBOXED" to 0)) }
    }
}
