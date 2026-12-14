package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive

/** Multi-application package targets only. Process names and components are different identities. */
object ApplicationPackageTargets {
    const val SET_IDS = "applicationSetIds"
    val providers = setOf(
        ApplicationCapabilities.LAUNCH,
        ApplicationCapabilities.RUNNING,
        ApplicationCapabilities.FOREGROUND,
    ) + ApplicationServices.packageActions + ApplicationServices.WINDOW_FOCUS + DeviceAppControls.batchActions

    fun packageKey(provider: String): String? = when(provider) {
        ApplicationCapabilities.LAUNCH, ApplicationCapabilities.RUNNING, ApplicationCapabilities.FOREGROUND -> "packageName"
        in ApplicationServices.packageActions, ApplicationServices.WINDOW_FOCUS, in DeviceAppControls.batchActions -> "packages"
        else -> null
    }

    /** Validate this child selection without validating unrelated, still-incomplete parent fields. */
    fun validateSelection(provider: String, packages: String, setIds: String, excluding: Boolean = false) {
        val key = if (excluding) "excludedPackages" else requireNotNull(packageKey(provider))
        val setKey = if (excluding) "excludedApplicationSetIds" else SET_IDS
        val extra = if (provider == DeviceAppControls.REMOVE_TASKS) {
            mapOf("scope" to JsonPrimitive(if (excluding) "ALL" else "SELECTED"))
        } else emptyMap()
        SystemControls.parse(ScriptNode(provider = provider, configuration = extra + mapOf(
            key to JsonPrimitive(packages), setKey to JsonPrimitive(setIds))), deferred = true)
    }
}

/** Detached execution-only snapshot. Never persisted in a node or retained by a prepared script. */
data class ResolvedApplicationPackages(val packages: List<String>)

/** Canonical target list after the store, directory and caller scope have been checked. */
data class ScopedApplicationTargets(
    val owner: Int,
    val groups: Map<Int, List<String>>,
    val validate: () -> Unit,
    val plans: Map<Int, SystemControlPlan> = emptyMap(),
)
