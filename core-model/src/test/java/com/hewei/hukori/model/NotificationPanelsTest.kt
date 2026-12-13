package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class NotificationPanelsTest {
    @Test fun catalogHasSixActionsAndFourConditionsWithoutExposingTriggers() {
        val definitions = NotificationPanels.definitions + NotificationHiding.definitions
        assertEquals(6, definitions.count { it.kind == CapabilityKind.ACTION })
        assertEquals(4, definitions.count { it.kind == CapabilityKind.CONDITION })
        assertEquals(10, definitions.map { it.id }.distinct().size)
        definitions.forEach { assertNotNull(SystemControls.definition(it.script!!.provider)) }
    }
    @Test fun unknownAndIndependentStatesArePreserved() {
        val state = NotificationPanelState(0, 1, 1, null, true, "INDEPENDENT")
        assertNull(state.value(NotificationPanels.SHADE_CLOSED))
        assertEquals(true, state.value(NotificationPanels.QS_CLOSED))
        assertFalse(NotificationPanels.opened(NotificationPanels.QS_CLOSED))
        assertTrue(NotificationPanels.opened(NotificationPanels.SHADE_OPENED))
        assertEquals(state, Wire.json.decodeFromString<NotificationPanelState>(Wire.json.encodeToString(state)))
    }
    @Test fun hidesDefaultToTemporaryAndPreserveAlertSettings() {
        val plan = NotificationHiding.parse(ScriptNode(provider = NotificationHiding.HIDE), false)
        assertEquals("false", plan.text("persistent")); assertEquals("KEEP", plan.text("alerting"))
        assertThrows(IllegalArgumentException::class.java) { NotificationHiding.parse(ScriptNode(provider = NotificationHiding.RESTORE), false) }
        assertThrows(IllegalArgumentException::class.java) { NotificationPanels.parse(ScriptNode(provider = NotificationPanels.QS_OPEN,
            configuration = mapOf("unexpected" to JsonPrimitive("value")))) }
    }
    @Test fun textMatchingUsesAllFieldsAndLinearRegexAndRejectsUnsupportedSyntax() {
        fun plan(pattern: String) = NotificationHiding.parse(ScriptNode(provider = NotificationHiding.HIDE, configuration = mapOf(
            "title" to JsonPrimitive(pattern), "titleMode" to JsonPrimitive("REGEX_FULL"), "packageName" to JsonPrimitive("test"))), false)
        val matcher = NotificationHideMatcher(plan("(hello|world)+").values)
        val data = HiddenNotificationData(0, "k", "test.app", 1, null, null, "helloworld", "")
        assertTrue(matcher.matches(data)); assertFalse(matcher.matches(data.copy(packageName = "other")))
        assertThrows(RuntimeException::class.java) { plan("(a)\\1") }
        assertThrows(IllegalArgumentException::class.java) { matcher.matches(data.copy(title = "a".repeat(NotificationHiding.MAX_TEXT + 1))) }
    }
    @Test fun numericNotificationIdsMatchTheirValidatedIntegerValue() {
        for ((input, id) in listOf("001" to 1, "+1" to 1, "-0" to 0, "-01" to -1)) {
            val plan = NotificationHiding.parse(ScriptNode(provider = NotificationHiding.HIDE,
                configuration = mapOf("notificationId" to JsonPrimitive(input))), false)
            val data = HiddenNotificationData(0, "key", "test.app", id, null, null, "", "")
            assertTrue("validated integer $input must match $id", NotificationHideMatcher(plan.values).matches(data))
            assertFalse(NotificationHideMatcher(plan.values).matches(data.copy(id = id + 1)))
        }
    }

}
