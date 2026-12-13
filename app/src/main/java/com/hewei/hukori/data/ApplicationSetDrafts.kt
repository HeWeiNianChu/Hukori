package com.hewei.hukori.data

import com.hewei.hukori.model.ApplicationSet
import com.hewei.hukori.model.ApplicationSetsSettings
import kotlinx.serialization.Serializable

@Serializable
data class ApplicationSetManagementDraft(
    val baseline: ApplicationSetsSettings,
    val working: ApplicationSetsSettings,
    val memberDraftIds: Set<String> = emptySet(),
) {
    /** Undo one deletion without reverting later edits or child-draft ownership. */
    fun restoreDeletedSet(set: ApplicationSet, originalIndex: Int): ApplicationSetManagementDraft {
        check(working.find(set.id) == null) { "应用集 ID 已存在，无法撤销删除" }
        val sets = working.sets.toMutableList()
        sets.add(originalIndex.coerceIn(0, sets.size), set)
        return copy(working = working.copy(sets = sets).validate())
    }
}

@Serializable
data class ApplicationSetMemberDraft(
    val baselineName: String? = null,
    val workingName: String = "",
    val baselinePackages: List<String> = emptyList(),
    val workingPackages: List<String> = emptyList(),
    val baselineDescription: String = "",
    val workingDescription: String = "",
)

internal object ApplicationSetDraftKeys {
    fun member(parent: String, setId: String) = "$parent:member:$setId"
}
