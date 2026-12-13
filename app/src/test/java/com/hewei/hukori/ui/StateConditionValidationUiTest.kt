package com.hewei.hukori.ui

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class StateConditionValidationUiTest {
    @Test fun nativeAndBuiltinComponentShareTheVisibleInputError() {
        val definition = requireNotNull(StateConditions.definition(StateConditions.BATTERY_LEVEL))
        val invalid = mapOf("value" to JsonPrimitive("101"))
        val native = NodeFragment(CapabilityKind.CONDITION, node = ScriptNode(provider = StateConditions.BATTERY_LEVEL, configuration = invalid))
        val component = NodeFragment(CapabilityKind.CONDITION, node = ScriptNode(component = CapabilityRef(definition.id, definition.version, invalid)))
        val message = stateConditionValidationMessage(native, null)
        assertNotNull(message)
        assertEquals(message, stateConditionValidationMessage(component, definition))
        assertNull(stateConditionValidationMessage(native.copy(node = native.node!!.copy(configuration = mapOf("value" to JsonPrimitive("0")))), null))
    }

    @Test fun calendarValidationFollowsOnlyTheVisibleMode() {
        val hiddenInvalidDate = mapOf("mode" to JsonPrimitive("WEEKDAYS"), "date" to JsonPrimitive("2026-02-30"))
        assertNull(stateConditionValidationMessage(StateConditions.CALENDAR, hiddenInvalidDate))
        assertNotNull(stateConditionValidationMessage(StateConditions.CALENDAR, hiddenInvalidDate + ("mode" to JsonPrimitive("DATE"))))
        assertNull(stateConditionValidationMessage(StateConditions.CALENDAR, hiddenInvalidDate + mapOf("mode" to JsonPrimitive("DATE"), "date" to JsonPrimitive("2028-02-29"))))
    }

    @Test fun newSystemStateFormsUseSameErrorsForNativeAndBuiltinAndIgnoreHiddenSlot() {
        val definition = SystemStateCapabilities.definition(SystemStateCapabilities.DATA_SIM)!!
        val args = mapOf("selection" to JsonPrimitive("SLOT"), "slot" to JsonPrimitive("0"))
        val native = NodeFragment(CapabilityKind.ACTION, node = ScriptNode(provider = SystemStateCapabilities.DATA_SIM, configuration = args))
        val component = NodeFragment(CapabilityKind.ACTION, node = ScriptNode(component = CapabilityRef(definition.id, definition.version, args)))
        val error = systemStateValidationMessage(native, null)
        assertNotNull(error); assertEquals(error, systemStateValidationMessage(component, definition))
        assertNull(systemStateValidationMessage(native.copy(node = native.node!!.copy(configuration = args + ("selection" to JsonPrimitive("NEXT")))), null))
    }
    @Test fun unrelatedNodesHaveNoStateConditionInlineError() {
        val node = NodeFragment(CapabilityKind.CONDITION, node = ScriptNode(provider = ConnectivityCapabilities.WIFI_CONNECTION))
        assertNull(stateConditionValidationMessage(node, null))
        assertNull(stateConditionValidationMessage(NodeFragment(CapabilityKind.ACTION, node = ScriptNode()), null))
    }
}
