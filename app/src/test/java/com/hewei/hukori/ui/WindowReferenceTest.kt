package com.hewei.hukori.ui

import com.hewei.hukori.model.DialogWindowLevel
import com.hewei.hukori.model.Wire
import org.junit.Assert.*
import org.junit.Test

class WindowReferenceTest {
    private val rows = listOf(
        DialogWindowLevel(2038, "TYPE_APPLICATION_OVERLAY", 12, true),
        DialogWindowLevel(2003, "TYPE_SYSTEM_ALERT", 10, true),
        DialogWindowLevel(2015, "TYPE_SECURE_SYSTEM_OVERLAY", 20, false, "仅系统宿主可用"),
    )

    @Test fun searchFindsOriginalNamesNumbersAndRestrictionsWithoutChangingMetadata() {
        assertEquals(listOf(rows[0]), filterWindowReference(rows, "  2038  "))
        assertEquals(listOf(rows[1]), filterWindowReference(rows, "system_alert"))
        assertEquals(listOf(rows[2]), filterWindowReference(rows, "仅系统"))
        assertTrue(filterWindowReference(rows, "absent").isEmpty())
        assertEquals(listOf(2015, 2038, 2003), filterWindowReference(rows, "").map { it.type })
        assertEquals(listOf(2038, 2003, 2015), rows.map { it.type })
    }

    @Test fun restoredRouteContainsOnlySessionIdentityAndTopic() {
        val route = Route.NodeReference("node-edit:owned-reference", NodeReferenceTopic.WINDOW_TYPES)
        val encoded = Wire.json.encodeToString(Route.NodeReference.serializer(), route)
        assertEquals(route, Wire.json.decodeFromString(Route.NodeReference.serializer(), encoded))
        assertFalse(encoded.contains("levels"))
        assertFalse(encoded.contains("configuration"))
    }
}
