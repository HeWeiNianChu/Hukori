package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Prepared off the event thread. No Store, PackageManager, APK access or expansion during matching. */
class ApplicationSetTargetIndex private constructor(
    val userId: Int,
    private val custom: Map<String, Set<String>>,
    private val presets: Map<String, Set<String>>,
    private val settingsRevision: Long,
    private val directoryCurrent: () -> Boolean,
    private val profiles: Map<Int, ApplicationProfileKey> = emptyMap(),
    private val scopedPresets: Map<String, Set<String>> = emptyMap(),
    private val currentPresets: Map<String, () -> Boolean> = emptyMap(),
    private val eventAccess: Map<Int, Set<String>> = emptyMap(),
) {
    constructor(userId: Int, settings: ApplicationSetsSettings, installed: List<InstalledApplication>? = null,
        modulesReady: Boolean = false, settingsRevision: Long = 0,
        directoryCurrent: () -> Boolean = { true }) : this(userId,
        settings.sets.associate { it.id to it.memberKeys },
        buildMap {
            if (installed != null) ApplicationSetCapabilities.builtins.forEach {
                if (it.id != ApplicationSetCapabilities.XPOSED || modulesReady)
                    put(it.id, ApplicationSetCapabilities.packageNames(settings, it.id, installed).toSet())
            }
        }, settingsRevision, directoryCurrent)

    /** Store commits publish immediately; a slow directory preparation must not restore old members. */
    internal fun withSettings(user: Int, settings: ApplicationSetsSettings, revision: Long): ApplicationSetTargetIndex {
        if (user == userId && revision < settingsRevision) return this
        return ApplicationSetTargetIndex(user, settings.sets.associate { it.id to it.memberKeys },
            if (user == userId) presets else emptyMap(), revision, if (user == userId) directoryCurrent else ({ false }),
            if (user == userId) profiles else emptyMap(), if (user == userId) scopedPresets else emptyMap(), if (user == userId) currentPresets else emptyMap(),
            if (user == userId) eventAccess else emptyMap())
    }
    internal fun preservingNewerSettings(current: ApplicationSetTargetIndex): ApplicationSetTargetIndex =
        if (current.userId == userId && current.settingsRevision > settingsRevision)
            ApplicationSetTargetIndex(userId, current.custom, presets, current.settingsRevision, directoryCurrent, profiles, scopedPresets, currentPresets, eventAccess)
        else this
    internal fun withoutPresets() = ApplicationSetTargetIndex(userId, custom, emptyMap(), settingsRevision, { false }, profiles.filterKeys { it == userId })

    fun withProfiles(profiles: Map<Int, ApplicationProfileKey>, scopedPresets: Map<String, Set<String>>,
        current: Map<String, () -> Boolean>, eventAccess: Map<Int, Set<String>> = emptyMap()) = ApplicationSetTargetIndex(userId, custom, presets, settingsRevision,
        directoryCurrent, profiles.toMap(), scopedPresets.toMap(), current.toMap(), eventAccess.mapValues { it.value.toSet() })

    fun acceptsUser(owner: Int, eventUser: Int) = owner == userId && profiles.containsKey(eventUser)

    fun acceptsEvent(owner: Int, eventUser: Int, provider: String): Boolean =
        acceptsUser(owner, eventUser) && (eventUser == owner || provider in eventAccess[eventUser].orEmpty())

    fun matches(selection: ApplicationTargetSelection, eventUser: Int, owners: Collection<String>): Boolean {
        val local = eventUser == userId || userId == -1 // Legacy independent routers have no scoped directory.
        val profile = profiles[eventUser]
        if (!local && profile == null) return false
        if (selection.packages.isEmpty() && selection.setIds.isEmpty()) return local
        for (id in selection.setIds) {
            if (id in custom) continue
            if (id in scopedPresets) { if (currentPresets[id]?.invoke() != true) return false }
            else if (id !in presets || !directoryCurrent()) return false
        }
        return owners.any { pkg ->
            val explicit = profile?.qualify(pkg)
            local && pkg in selection.packages || explicit != null && explicit in selection.packages || selection.setIds.any { id ->
                val members = custom[id]
                when {
                    members != null -> local && pkg in members || explicit != null && explicit in members
                    id in scopedPresets -> profile != null && id.substringAfter('@') == profile.encoded && pkg in scopedPresets.getValue(id)
                    else -> local && pkg in presets.getValue(id)
                }
            }
        }
    }
    companion object {
        val EMPTY = ApplicationSetTargetIndex(-1, ApplicationSetsSettings())
        fun requiredSets(rules: Collection<RuleDefinition>): Set<String> = rules.asSequence().filter { it.enabled }
            .flatMap { it.triggerInstances().asSequence() }.filter { it.enabled }
            .filter { it.spec.provider in ApplicationTriggers.ids || it.spec.provider == ScreenshotTriggers.ID }
            .flatMap { ApplicationTargetSelection.from(it.spec).setIds.asSequence() }.toSet()
    }
}
