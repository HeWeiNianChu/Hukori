package com.hewei.hukori.ui

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ApplicationPickerVisitTest {
    @Test fun reopeningSameNodeUsesSeparateSaveableStateIdentity() {
        val leaving = Route.ApplicationPicker("node-edit:shared")
        val reopened = Route.ApplicationPicker(leaving.editKey)
        assertEquals(leaving.editKey, reopened.editKey)
        assertNotEquals(leaving, reopened)
        assertNotEquals(leaving.toString(), reopened.toString())
    }

    @Test fun restorationKeepsTheCurrentVisitAndItsStateNamespace() {
        val original: Route = Route.ApplicationPicker("node-edit:rotation",
            preparedDraftKey = "picker-v2:application-picker:prepared")
        val restored = Json.decodeFromString(Route.serializer(), Json.encodeToString(Route.serializer(), original))
        assertEquals(original, restored)
        assertEquals(original.toString(), restored.toString())
    }

    @Test fun legacyRouteAcquiresAnIdentityThatSurvivesItsNextRestore() {
        val legacy = Json.decodeFromString(Route.ApplicationPicker.serializer(), """{"editKey":"node-edit:legacy"}""")
        assertTrue(legacy.visitId.isNotBlank())
        assertNull(legacy.preparedDraftKey)
        val restored = Json.decodeFromString(Route.ApplicationPicker.serializer(),
            Json.encodeToString(Route.ApplicationPicker.serializer(), legacy))
        assertEquals(legacy, restored)
    }
}
