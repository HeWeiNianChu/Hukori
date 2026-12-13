package com.hewei.hukori.ui

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ApplicationActionPickerDraftTest {
    @Test fun backgroundExclusionsUseInstanceArgumentsAndStayDetachedFromParent() {
        val exclusions = mapOf(
            "excludedPackages" to JsonPrimitive("com.example.keep"),
            "excludedApplicationSetIds" to JsonPrimitive("personal"),
        )
        val template = ScriptNode(provider = ApplicationActions.CLEAR_BACKGROUND,
            configuration = mapOf("excludedPackages" to JsonPrimitive("com.example.default")))
        val fragment = NodeFragment(CapabilityKind.ACTION, node = ScriptNode(
            component = CapabilityRef("builtin-background", 1, exclusions + ("unrelated" to JsonPrimitive(true)))))
        val before = fragment.copy()
        val draft = applicationActionPickerDraft(fragment, template, "picker-v2:test-background")
        assertEquals(exclusions, draft.actions.single().configuration)
        assertEquals(before, fragment)
        assertEquals("picker-v2:test-background", draft.id)
    }

    @Test fun finishActivityKeepsItsComponentWithoutAdoptingApplicationSets() {
        val target = mapOf("packageName" to JsonPrimitive("com.example.target"),
            "activityClass" to JsonPrimitive("com.example.target.MainActivity"))
        val fragment = NodeFragment(CapabilityKind.ACTION, node = ScriptNode(
            provider = ApplicationActions.FINISH_ACTIVITY,
            configuration = target + ("applicationSetIds" to JsonPrimitive("unrelated"))))
        val draft = applicationActionPickerDraft(fragment, null, "picker-v2:test-activity")
        assertEquals(target, draft.actions.single().configuration)
    }

    @Test fun conditionTargetsKeepTheirSingularPackageKeyAndApplicationSets() {
        val targets = mapOf("packageName" to JsonPrimitive("com.example.target"),
            "applicationSetIds" to JsonPrimitive("personal"))
        for (provider in listOf(ApplicationCapabilities.RUNNING, ApplicationCapabilities.FOREGROUND)) {
            val fragment = NodeFragment(CapabilityKind.CONDITION, node = ScriptNode(
                provider = provider, configuration = targets + ("packages" to JsonPrimitive("unrelated"))))
            val draft = applicationActionPickerDraft(fragment, null, "picker-v2:test-condition")
            assertEquals(provider, targets, draft.actions.single().configuration)
        }
    }
}
