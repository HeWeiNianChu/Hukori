package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive

/** Multi-application package targets only. Process names and components are different identities. */
object ApplicationPackageTargets {
    const val SET_IDS = "applicationSetIds"
    val providers = setOf(ApplicationCapabilities.RUNNING, ApplicationCapabilities.FOREGROUND) +
        ApplicationServices.packageActions + ApplicationServices.WINDOW_FOCUS

    fun packageKey(provider: String): String? = when(provider) {
        ApplicationCapabilities.RUNNING, ApplicationCapabilities.FOREGROUND -> "packageName"
        in ApplicationServices.packageActions, ApplicationServices.WINDOW_FOCUS -> "packages"
        else -> null
    }

    /** Validate this child selection without validating unrelated, still-incomplete parent fields. */
    fun validateSelection(provider: String, packages: String, setIds: String) {
        val key = requireNotNull(packageKey(provider))
        SystemControls.parse(ScriptNode(provider = provider, configuration = mapOf(
            key to JsonPrimitive(packages), SET_IDS to JsonPrimitive(setIds))), deferred = true)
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
