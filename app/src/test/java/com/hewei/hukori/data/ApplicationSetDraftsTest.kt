package com.hewei.hukori.data

import com.hewei.hukori.model.ApplicationSet
import com.hewei.hukori.model.ApplicationSetCapabilities
import com.hewei.hukori.model.ApplicationSetsSettings
import org.junit.Assert.*
import org.junit.Test

class ApplicationSetDraftsTest {
    private val removed = ApplicationSet(id = "removed", name = "Removed", createdAt = 0)
    private val retained = ApplicationSet(id = "retained", name = "Retained", createdAt = 0)
    private val baseline = ApplicationSetsSettings(listOf(removed, retained))

    @Test fun undoRestoresOnlyDeletedSetAndRetainsSubsequentEdits() {
        val edited = retained.copy(description = "Edited after deletion", packages = listOf("example.app"))
        val added = ApplicationSet(id = "added", name = "Added", createdAt = 0)
        val current = ApplicationSetManagementDraft(
            baseline = baseline,
            working = ApplicationSetsSettings(listOf(edited, added)),
            memberDraftIds = setOf("retained", "added"),
        )
        val restored = current.restoreDeletedSet(removed, 0)
        assertEquals(listOf(removed, edited, added), restored.working.sets)
        assertSame(current.baseline, restored.baseline)
        assertEquals(current.memberDraftIds, restored.memberDraftIds)
        assertEquals(listOf(edited, added), current.working.sets)
    }

    @Test fun undoClampsFormerIndexAfterOtherEntriesWereRemoved() {
        val current = ApplicationSetManagementDraft(baseline, ApplicationSetsSettings())
        assertEquals(listOf(removed), current.restoreDeletedSet(removed, 1).working.sets)
    }

    @Test fun undoRejectsReusedIdentityWithoutOverwritingCurrentEntry() {
        val replacement = removed.copy(name = "Replacement")
        val current = ApplicationSetManagementDraft(baseline, ApplicationSetsSettings(listOf(replacement)))
        assertThrows(IllegalStateException::class.java) { current.restoreDeletedSet(removed, 0) }
        assertEquals(listOf(replacement), current.working.sets)
    }

    @Test fun undoKeepsNameAndCapacityValidation() {
        val reusedName = retained.copy(name = removed.name)
        val current = ApplicationSetManagementDraft(baseline, ApplicationSetsSettings(listOf(reusedName)))
        assertThrows(IllegalArgumentException::class.java) { current.restoreDeletedSet(removed, 0) }
        val full = ApplicationSetManagementDraft(baseline, ApplicationSetsSettings(
            List(ApplicationSetCapabilities.MAX_SETS) { ApplicationSet(id = "set_$it", name = "Set $it", createdAt = 0) }))
        assertThrows(IllegalArgumentException::class.java) { full.restoreDeletedSet(removed, 0) }
    }
}
