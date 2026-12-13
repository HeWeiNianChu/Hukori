package com.hewei.hukori.model

import kotlinx.serialization.Serializable

/** Presentation only. Never used as a variable key, runtime label, match expression or business ID. */
@Serializable data class EditorMetadata(
    val name: String = "",
    val collections: Map<String, String> = emptyMap(),
) {
    fun canonical(): EditorMetadata = copy(
        collections = collections.filterValues { it.isNotBlank() },
    )
}
