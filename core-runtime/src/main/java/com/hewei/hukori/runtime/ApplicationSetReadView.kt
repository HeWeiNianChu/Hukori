package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** One call retains one settings generation and one row publication for each participating profile. */
class ApplicationSetReadView(
    private val settings: ApplicationSetsSettings,
    private val owner: ApplicationProfileKey,
    private val users: Map<ApplicationProfileKey, Int>,
    private val load: (Int, Boolean) -> InstalledApplicationCatalog.Snapshot,
    private val checkActive: () -> Unit,
) {
    private val directories = mutableMapOf<ApplicationProfileKey, InstalledApplicationCatalog.Snapshot>()
    private val required = LinkedHashSet<ApplicationProfileKey>()
    // Captured keys already validate canonical directory/serial tokens. Keep this
    // index within the same read view; availability is still checked on every use.
    private var profilesByToken: Map<String, ApplicationProfileKey>? = null
    private var lastToken: String? = null
    private var lastProfile: ApplicationProfileKey? = null
    private var verifiedProfile: ApplicationProfileKey? = null
    val participating: Set<ApplicationProfileKey> get() = required

    private fun use(key: ApplicationProfileKey): Int {
        checkActive()
        val user = users[key] ?: throw CapabilityUnavailable("所选应用资料不可用，请重新选择")
        required.add(key)
        verifiedProfile = key
        return user
    }

    private fun checkMemberProfile(key: ApplicationProfileKey) {
        if (key === verifiedProfile) {
            checkActive()
        } else {
            use(key)
        }
    }

    private fun rows(key: ApplicationProfileKey, modules: Boolean = false): InstalledApplicationCatalog.Rows {
        val user = use(key)
        val snapshot = directories[key]
        if (snapshot != null && (!modules || snapshot.modulesReady)) return snapshot.rows
        return load(user, modules).also { directories[key] = it }.rows
    }

    private fun app(value: String): ApplicationReference {
        require(value.length <= ApplicationReference.MAX_LENGTH) { "无效应用目标" }
        val at = value.indexOf('@')
        val name = if (at < 0) value else value.substring(0, at)
        require(ApplicationActions.validPackage(name)) { "无效应用目标" }
        val key = if (at < 0) owner else {
            val cachedToken = lastToken
            val cachedProfile = lastProfile
            val tokenLen = value.length - at - 1
            if (cachedToken != null && cachedProfile != null && tokenLen == cachedToken.length &&
                value.regionMatches(at + 1, cachedToken, 0, tokenLen)) {
                cachedProfile
            } else {
                val token = value.substring(at + 1)
                val profiles = profilesByToken ?: users.keys.associateBy { it.encoded }.also { profilesByToken = it }
                val resolved = profiles[token] ?: requireNotNull(ApplicationProfileKey.parse(token)) { "无效应用目标" }
                if (resolved in users) {
                    lastToken = token
                    lastProfile = resolved
                }
                resolved
            }
        }
        checkMemberProfile(key)
        return ApplicationReference(name, key)
    }

    fun expand(explicit: Collection<String>, ids: Collection<String>, limit: Int): List<ApplicationReference> {
        require(ids.size <= ApplicationSetCapabilities.MAX_ACTION_SET_IDS && limit in 1..ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS)
        var estimated = explicit.size
        if (ids.isNotEmpty()) {
            for (id in ids) {
                val custom = settings.find(id)
                if (custom != null) estimated += custom.packages.size
            }
        }
        val capacity = ((minOf(estimated, limit) / 0.75f).toInt() + 1).coerceAtLeast(16)
        val result = LinkedHashSet<ApplicationReference>(capacity)
        fun add(ref: ApplicationReference) {
            result.add(ref)
            require(result.size <= limit) { "应用与应用集成员超过 $limit 个" }
        }
        explicit.forEach { add(app(it)) }
        if (ids.isEmpty()) return ArrayList(result)
        val sets = ids.map { requireNotNull(ApplicationReference.set(it)) { "应用集选择无效" } }
        // Request classification on the first read of each profile that will need it. A union
        // containing both ALL and XPOSED must never mix two publications for the same profile.
        var classified: HashSet<ApplicationProfileKey>? = null
        for (ref in sets) {
            if (ref.name == ApplicationSetCapabilities.XPOSED) {
                (classified ?: HashSet<ApplicationProfileKey>().also { classified = it }).add(ref.profile ?: owner)
            }
        }
        // A repeated set reads the same captured settings and directory publication.
        // Keep its first position without reparsing and allocating every member again.
        val expanded = if (sets.size > 1) HashSet<ApplicationReference>((sets.size / 0.75f).toInt() + 1) else null
        for (ref in sets) {
            if (expanded != null && !expanded.add(ref)) {
                checkActive()
                continue
            }
            if (ApplicationSetCapabilities.isBuiltin(ref.name)) {
                val key = ref.profile ?: owner
                for (item in rows(key, classified != null && key in classified!!).applications) {
                    checkActive()
                    if (includes(ref.name, item)) add(ApplicationReference(item.packageName, key))
                }
            } else {
                val set = requireNotNull(settings.find(ref.name)) { "应用集不存在：${ref.name}" }
                for (pkg in set.packages) {
                    add(app(pkg))
                }
            }
        }
        return ArrayList(result)
    }

    fun members(id: String): List<InstalledApplication> = expand(emptyList(), listOf(id), ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS).map { ref ->
        val key = requireNotNull(ref.profile)
        rows(key).byPackage[ref.name]?.copy(profile = key)
            ?: InstalledApplication(ref.name, ref.name, false, userId = users.getValue(key), isInstalled = false, profile = key)
    }

    fun installed(value: String): Boolean = app(value).let { rows(requireNotNull(it.profile)).byPackage.containsKey(it.name) }

    fun contains(id: String, value: String): Boolean {
        val target = app(value)
        val scope = requireNotNull(ApplicationReference.set(id)) { "应用集选择无效" }
        val key = requireNotNull(target.profile)
        if (!ApplicationSetCapabilities.isBuiltin(scope.name)) {
            val set = settings.find(scope.name) ?: return false
            return key.qualify(target.name) in set.memberKeys || key == owner && target.name in set.memberKeys
        }
        use(scope.profile ?: owner)
        if ((scope.profile ?: owner) != key) return false
        val found = rows(key, scope.name == ApplicationSetCapabilities.XPOSED).byPackage[target.name] ?: return false
        return includes(scope.name, found)
    }

    private fun includes(id: String, app: InstalledApplication) = when (id) {
        ApplicationSetCapabilities.ALL -> true
        ApplicationSetCapabilities.SYSTEM -> app.isSystem
        ApplicationSetCapabilities.USER -> !app.isSystem
        ApplicationSetCapabilities.XPOSED -> app.isXposedModule
        else -> false
    }
}
