package com.hewei.hukori.hook

import android.app.ActivityManager
import android.app.usage.StorageStatsManager
import android.content.*
import android.content.pm.*
import android.net.Uri
import android.os.*
import android.os.storage.StorageManager
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.security.MessageDigest
import java.util.Collections

/** The controller owns preparation/in-flight leases, dedicated bounded lanes, deadlines and true retirement. */
internal class ApplicationInfoControls(private val context: Context, private val access: SystemControlAccess,
    private val selected: Int, private val profiles: SystemDirectoryProfiles, directory: SystemApplicationDirectory) : InteractionAction() {
    private val source = lazy { ApplicationInfoSource(context, access, directory) }
    private val reader = lazy { AppInfoReader(source.value, selected) }
    override val valid get() = !source.isInitialized() || source.value.valid
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        val spec = AppInfoAction.spec(plan)
        val key = ApplicationProfileKey.parse(spec.userId)
        if (key == null && (spec.userId == "CURRENT" || spec.userId.toIntOrNull() == selected)) return reader.value.read(spec, token)
        val scope = profiles.scope(selected)
        val profile = scope.profiles.singleOrNull { if (key == null) it.userId == spec.userId.toIntOrNull() else it.key == key }
            ?: throw CapabilityUnavailable("查询目标所属资料不可用")
        if (profile != scope.owner) {
            val metadata = setOf(AppInfoFieldGroup.BASIC, AppInfoFieldGroup.COMPONENTS, AppInfoFieldGroup.SIGNATURES)
            require(spec.target != AppInfoTarget.FOREGROUND && metadata.containsAll(spec.groups)) { "跨资料目录仅提供应用元数据" }
        }
        return reader.value.read(spec.copy(userId = profile.userId.toString()), token).also {
            check(profiles.resolve(selected, profile.key) == profile) { "查询期间应用资料已变更" }
        }
    }
    override fun close() { if(reader.isInitialized()) reader.value.close() else if(source.isInitialized()) source.value.close() }
}

/** Prepared IPackageManager (long/int flags), then the equivalent scoped public PM fallback. No probing writes. */
internal class ApplicationInfoSource(private val base: Context, private val access: SystemControlAccess,
    private val directory: SystemApplicationDirectory? = null) : AppInfoSource {
    private val services = ArrayList<SystemControlAccess.Service>()
    private val contexts = HashMap<Int, Context>()
    private val userContexts = HukoriUserContext(base)
    private val orphaned = ArrayList<AutoCloseable>()
    private var closed = false
    private fun own(service: SystemControlAccess.Service) = service.also { services += it }
    private val pmService by lazy { own(access.service("package", "android.content.pm.IPackageManager")) }
    private val pm by lazy { HukoriCallTarget(pmService.api, pmService.type) }
    private val longInfo by lazy { pm.optional("getPackageInfo", PackageInfo::class.java, String::class.java, java.lang.Long.TYPE, Integer.TYPE) }
    private val intInfo by lazy { pm.optional("getPackageInfo", PackageInfo::class.java, String::class.java, Integer.TYPE, Integer.TYPE) }
    private val amService by lazy { own(access.service("activity", "android.app.IActivityManager")) }
    private val am by lazy { HukoriCallTarget(amService.api, amService.type) }
    private val processes by lazy { am.optional("getRunningAppProcesses", List::class.java) }
    private val taskService by lazy { access.optionalService("activity_task", "android.app.IActivityTaskManager")?.let(::own) ?: amService }
    private val tasks by lazy { HukoriCallTarget(taskService.api, taskService.type) }
    private val modernTasks by lazy { tasks.optional("getTasks", List::class.java, Integer.TYPE, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE, Integer.TYPE) }
    private val oldTasks by lazy { tasks.optional("getTasks", List::class.java, Integer.TYPE) }
    private val taskUser by lazy { ApplicationMembers.field(ActivityManager.RunningTaskInfo::class.java, "userId") { it == Integer.TYPE } }
    private val taskDisplay by lazy { ApplicationMembers.field(ActivityManager.RunningTaskInfo::class.java, "displayId") { it == Integer.TYPE } }
    private val taskFocus by lazy {
        try { ApplicationMembers.field(ActivityManager.RunningTaskInfo::class.java, "isFocused") { it == java.lang.Boolean.TYPE } }
        catch(_: NoSuchFieldException) { null }
    }
    private val localFocus by lazy {
        try {
            if(access.type("com.android.server.wm.ActivityTaskManagerService").isInstance(taskService.api))
                HukoriApplicationFocus(taskService.api, access::type) else null
        } catch(_: ReflectiveOperationException) { null } // Actual layout absent; the task focus-bit route remains independent.
    }
    val valid get() = !closed && services.all { it.valid }
    private fun context(user: Int): Context {
        check(!closed)
        require(user in contexts || contexts.size < 8) { "应用信息用户上下文过多" }
        return contexts.getOrPut(user) { userContexts.forUser(user) }
    }
    override fun watch(userId: Int, invalidate: (String?) -> Unit): AutoCloseable? {
        val context = context(userId)
        val registrations = ArrayList<BroadcastReceiver>()
        fun remove() {
            var failure: Throwable? = null
            registrations.toList().forEach { receiver ->
                try { context.unregisterReceiver(receiver); registrations.remove(receiver) }
                catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) }
            }
            failure?.let { throw it }
        }
        val resource = AutoCloseable { remove() }
        try {
            fun register(filter: IntentFilter, packages: Boolean) {
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        invalidate(if(packages) intent?.data?.schemeSpecificPart else null)
                    }
                }
                // All actions below are protected platform events. No app-originated invalidations.
                context.registerReceiver(receiver, filter, null, Handler(Looper.getMainLooper()),
                    if(Build.VERSION.SDK_INT >= 33) Context.RECEIVER_NOT_EXPORTED else 0)
                registrations += receiver
            }
            register(IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED); addAction(Intent.ACTION_PACKAGE_CHANGED)
                addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED); addDataScheme("package")
            }, true)
            register(IntentFilter().apply {
                addAction(Intent.ACTION_CONFIGURATION_CHANGED); addAction(Intent.ACTION_LOCALE_CHANGED)
                addAction(Intent.ACTION_USER_UNLOCKED)
                // @hide protected broadcast in AOSP Intent; absent from the public SDK stubs.
                addAction("android.intent.action.USER_STOPPED")
                addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_AVAILABLE); addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_UNAVAILABLE)
            }, false)
            return resource
        } catch(t: Throwable) {
            try { resource.close() } catch(cleanup: Throwable) { orphaned += resource; t.addSuppressed(cleanup); throw t }
            // Querying is still valid without caching; no periodic registration or refresh retry.
            return null
        }
    }
    @Suppress("DEPRECATION") private fun packageInfo(user: Int, pkg: String, flags: Int): PackageInfo? {
        val modern = longInfo
        return when {
            modern != null -> modern.invokeWithArguments(pkg, flags.toLong(), user) as? PackageInfo
            intInfo != null -> intInfo!!.invokeWithArguments(pkg, flags, user) as? PackageInfo
            else -> try { context(user).packageManager.getPackageInfo(pkg, flags) } catch(_: PackageManager.NameNotFoundException) { null }
        }
    }
    override fun names(userId: Int, token: RunToken): List<AppInfoCandidate> {
        val snapshot = checkNotNull(directory) { "当前读取器未绑定应用目录" }.indexedSnapshot(userId, token::check)
        return snapshot.entries.map { entry ->
            token.check()
            require(entry.exactLabel.length <= 4096) { "应用名称过长" }
            AppInfoCandidate(entry.application.packageName, entry.exactLabel, userId)
        }
    }
    override fun foreground(userId: Int, displayId: Int, token: RunToken): String? =
        focusedActivity(userId, displayId, token)?.packageName
    @Suppress("DEPRECATION") fun focusedActivity(userId: Int, displayId: Int, token: RunToken): AppInfoFocusedActivity? {
        token.check()
        localFocus?.let { return it.activity(userId, displayId).also { token.check() } }
        val focus = taskFocus ?: throw CapabilityUnavailable("当前系统没有已确认的按显示屏焦点读取契约；不以最近任务冒充前台应用")
        val rows = when {
            modernTasks != null -> modernTasks!!.invokeWithArguments(128, false, false, displayId) as? List<*>
            oldTasks != null -> oldTasks!!.invokeWithArguments(128) as? List<*>
            else -> context(userId).getSystemService(ActivityManager::class.java).getRunningTasks(128)
        } ?: throw CapabilityUnavailable("系统未提供前台任务")
        require(rows.size < 128) { "前台任务读取超过预算，无法确认完整性" }
        val snapshot = rows.map { row ->
            require(row is ActivityManager.RunningTaskInfo) { "前台任务类型不匹配" }
            AppInfoFocusedTask(taskUser.getInt(row), taskDisplay.getInt(row), row.topActivity?.packageName,
                focus.getBoolean(row), row.topActivity?.className)
        }
        token.check()
        return AppInfoFocus.activity(snapshot, userId, displayId)
    }

    private fun running(user: Int, token: RunToken): List<ActivityManager.RunningAppProcessInfo> {
        token.check()
        val raw = processes?.invokeWithArguments() as? List<*>
            ?: throw CapabilityUnavailable("系统未提供完整运行进程列表")
        require(raw.size <= 4096) { "运行进程超过读取预算" }
        return raw.map { it as? ActivityManager.RunningAppProcessInfo ?: throw CapabilityUnavailable("进程列表类型不匹配") }
            .filter { it.uid / 100000 == user }
    }
    @Suppress("DEPRECATION") override fun read(userId: Int, packageName: String, groups: Set<AppInfoFieldGroup>, displayId: Int, token: RunToken): AppInfoBatch {
        token.check()
        var flags = PackageManager.MATCH_DISABLED_COMPONENTS
        if(AppInfoFieldGroup.COMPONENTS in groups) flags = flags or PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS
        if(AppInfoFieldGroup.PERMISSIONS in groups) flags = flags or PackageManager.GET_PERMISSIONS
        if(AppInfoFieldGroup.SIGNATURES in groups) flags = flags or if(Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val info = packageInfo(userId, packageName, flags) ?: return AppInfoBatch(false)
        val app = requireNotNull(info.applicationInfo) { "系统未提供应用元数据" }
        check(app.uid / 100000 == userId) { "应用元数据用户不匹配" }
        val ctx = context(userId)
        val manager = ctx.packageManager
        val processRows by lazy { runCatching { running(userId, token).filter { packageName in it.pkgList.orEmpty() } } }
        val result = LinkedHashMap<AppInfoFieldGroup, AppInfoGroupData>()
        groups.forEach { group ->
            token.check()
            val fields = ApplicationInfoFields(token)
            when(group) {
                AppInfoFieldGroup.BASIC -> {
                    fields.put("packageName", info.packageName); fields.put("userId", userId)
                    fields.read("appLabel") { app.loadLabel(manager).toString() }
                    fields.put("uid", app.uid); fields.put("appId", app.uid % 100000)
                    fields.put("versionCode", if(Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong() and 0xffffffffL)
                    fields.put("versionName", info.versionName); fields.put("enabled", app.enabled)
                    fields.put("systemApp", app.flags and ApplicationInfo.FLAG_SYSTEM != 0)
                    fields.put("updatedSystemApp", app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0)
                    fields.put("minSdk", app.minSdkVersion); fields.put("targetSdk", app.targetSdkVersion)
                    fields.put("firstInstallTime", info.firstInstallTime); fields.put("lastUpdateTime", info.lastUpdateTime)
                    fields.put("sourceDir", app.sourceDir); fields.put("splitSourceDirs", app.splitSourceDirs.orEmpty().toList())
                    fields.put("dataDir", app.dataDir); fields.put("deviceProtectedDataDir", app.deviceProtectedDataDir)
                    fields.put("nativeLibraryDir", app.nativeLibraryDir)
                }
                AppInfoFieldGroup.INSTALL_SOURCE -> fields.read("installSource") { installSource(manager, packageName, fields) }
                AppInfoFieldGroup.STATE -> {
                    fields.read("isRunning") { processRows.getOrThrow().isNotEmpty() }
                    fields.read("isForeground") { foreground(userId, displayId, token) == packageName }
                }
                AppInfoFieldGroup.PROCESSES -> fields.read("processes") { processRows.getOrThrow().map { row ->
                    mapOf("pid" to row.pid, "uid" to row.uid, "processName" to row.processName, "importance" to row.importance,
                        "packages" to row.pkgList.orEmpty().toList())
                } }
                AppInfoFieldGroup.COMPONENTS -> {
                    fields.read("activities") { components(info.activities) }
                    fields.read("services") { components(info.services) }
                    fields.read("receivers") { components(info.receivers) }
                    fields.read("providers") { components(info.providers) }
                }
                AppInfoFieldGroup.PERMISSIONS -> {
                    fields.read("requestedPermissions") {
                        require(info.requestedPermissions.orEmpty().size <= AppInfoAction.MAX_COMPONENTS)
                        info.requestedPermissions.orEmpty().mapIndexed { index, name ->
                            val state = info.requestedPermissionsFlags?.getOrNull(index)
                            if(state == null) fields.missing("requestedPermissions.$index.granted", "系统未返回权限标志")
                            mapOf("name" to name, "granted" to state?.let { it and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0 }, "flags" to state)
                        }
                    }
                    fields.read("declaredPermissions") {
                        require(info.permissions.orEmpty().size <= AppInfoAction.MAX_COMPONENTS)
                        info.permissions.orEmpty().map { mapOf("name" to it.name, "group" to it.group, "protectionLevel" to it.protectionLevel, "flags" to it.flags) }
                    }
                }
                AppInfoFieldGroup.SIGNATURES -> fields.read("signatures") { signatures(info, fields) }
                AppInfoFieldGroup.ICON -> {
                    fields.read("iconUri") { icon(ctx, app, info, token) }
                    fields.put("iconLifetime", "CACHE")
                }
                AppInfoFieldGroup.STORAGE -> fields.read("storage") {
                    val stats = requireNotNull(ctx.getSystemService(StorageStatsManager::class.java)) { "空间统计服务不可用" }
                        .queryStatsForPackage(app.storageUuid ?: StorageManager.UUID_DEFAULT, packageName, UserHandle.getUserHandleForUid(app.uid))
                    mapOf("appBytes" to stats.appBytes, "dataBytes" to stats.dataBytes, "cacheBytes" to stats.cacheBytes, "dataIncludesCache" to true)
                }
            }
            token.check(); result[group] = fields.result()
        }
        return AppInfoBatch(true, result)
    }
    @Suppress("DEPRECATION") private fun installSource(pm: PackageManager, pkg: String, fields: ApplicationInfoFields): Map<String, Any?> {
        if(Build.VERSION.SDK_INT >= 30) {
            val source = pm.getInstallSourceInfo(pkg)
            return mapOf("installingPackageName" to source.installingPackageName, "initiatingPackageName" to source.initiatingPackageName,
                "originatingPackageName" to source.originatingPackageName,
                "packageSource" to if(Build.VERSION.SDK_INT >= 33) source.packageSource else null,
                "updateOwnerPackageName" to if(Build.VERSION.SDK_INT >= 34) source.updateOwnerPackageName else null)
        }
        listOf("initiatingPackageName", "originatingPackageName", "packageSource", "updateOwnerPackageName").forEach {
            fields.missing("installSource.$it", "当前安装来源接口没有此字段")
        }
        return mapOf("installingPackageName" to pm.getInstallerPackageName(pkg), "initiatingPackageName" to null,
            "originatingPackageName" to null, "packageSource" to null, "updateOwnerPackageName" to null)
    }
    @Suppress("DEPRECATION") private fun signatures(info: PackageInfo, fields: ApplicationInfoFields): Map<String, Any?> {
        fun digests(signatures: Array<Signature>?): List<String> {
            require(signatures.orEmpty().size <= 64) { "签名数量超过预算" }
            return signatures.orEmpty().map { signature ->
                val bytes = signature.toByteArray(); require(bytes.size <= 1024 * 1024) { "签名超过预算" }
                sha256(bytes)
            }
        }
        if(Build.VERSION.SDK_INT >= 28) {
            val signing = requireNotNull(info.signingInfo) { "系统未提供签名信息" }
            return mapOf("algorithm" to "SHA-256", "current" to digests(signing.apkContentsSigners),
                "history" to if(signing.hasMultipleSigners()) {
                    fields.missing("signatures.history", "多签名应用没有轮换历史"); null
                } else digests(signing.signingCertificateHistory), "multipleSigners" to signing.hasMultipleSigners())
        }
        val current = digests(info.signatures)
        check(current.isNotEmpty()) { "系统未提供签名信息" }
        fields.missing("signatures.history", "当前签名接口不提供轮换历史")
        return mapOf("algorithm" to "SHA-256", "current" to current, "history" to null, "multipleSigners" to (current.size > 1))
    }
    private fun components(rows: Array<out ComponentInfo>?): List<Map<String, Any?>> {
        require(rows.orEmpty().size <= AppInfoAction.MAX_COMPONENTS) { "组件数量超过预算" }
        return rows.orEmpty().map { component -> buildMap {
            put("name", component.name); put("packageName", component.packageName); put("processName", component.processName)
            put("enabled", component.enabled); put("exported", when(component) { is ActivityInfo -> component.exported; is ServiceInfo -> component.exported; is ProviderInfo -> component.exported; else -> null })
            put("directBootAware", component.directBootAware)
            when(component) {
                is ActivityInfo -> { put("permission", component.permission); put("targetActivity", component.targetActivity) }
                is ServiceInfo -> { put("permission", component.permission); put("flags", component.flags) }
                is ProviderInfo -> { put("authority", component.authority); put("readPermission", component.readPermission); put("writePermission", component.writePermission); put("grantUriPermissions", component.grantUriPermissions) }
            }
        } }
    }
    private fun icon(context: Context, app: ApplicationInfo, info: PackageInfo, token: RunToken): String {
        val authority = Uri.parse("content://com.hewei.hukori.app-info-icons")
        val config = context.resources.configuration
        val key = sha256("${app.uid}/${app.packageName}/${info.lastUpdateTime}/${app.sourceDir}/${config.locales.toLanguageTags()}/${config.densityDpi}/${config.uiMode}".toByteArray())
        val resolver = context.contentResolver
        fun qualified(value: String): String {
            val uri = Uri.parse(value)
            require(uri.scheme == "content" && uri.authority == authority.authority && uri.pathSegments == listOf(key)) { "图标提供者返回了无效 URI" }
            // AOSP ContentProvider.maybeAddUserId / Transport strips this prefix before
            // provider callbacks. Preserve target-user routing outside this Context.
            return uri.buildUpon().encodedAuthority("${app.uid / 100000}@${uri.encodedAuthority}").build().toString()
        }
        resolver.call(authority, "lookup", key, null)?.getString("uri")?.let { return qualified(it) }
        token.check()
        // Resource inflation, bitmap allocation and PNG encoding stay in the app's own process.
        val extras = Bundle().apply {
            putString("packageName", app.packageName); putInt("uid", app.uid)
            putLong("lastUpdateTime", info.lastUpdateTime)
        }
        return qualified(requireNotNull(resolver.call(authority, "render", key, extras)?.getString("uri")) { "图标存储未确认" })
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }
    override fun close() {
        closed = true
        var failure: Throwable? = null
        orphaned.toList().forEach { resource ->
            try { resource.close(); orphaned.remove(resource) } catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) }
        }
        services.toList().forEach { service ->
            try { service.close(); services.remove(service) } catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) }
        }
        if(failure == null) contexts.clear()
        failure?.let { throw it }
    }
}

internal class ApplicationInfoFields(private val token: RunToken) {
    private val values = linkedMapOf<String, Any?>()
    private val errors = linkedMapOf<String, String>()
    private var cacheable = true
    fun missing(key: String, reason: String) { errors[key] = reason.take(512) }
    fun put(key: String, value: Any?) {
        values[key] = value
        fun absent(path: String, item: Any?, depth: Int) {
            require(depth <= 12) { "应用信息结构超出预算" }
            when(item) {
                null -> errors.putIfAbsent(path, "应用未声明或系统未提供此可选字段")
                is Map<*, *> -> item.forEach { (k, v) -> absent("$path.$k", v, depth + 1) }
                is List<*> -> item.forEachIndexed { index, v -> absent("$path.$index", v, depth + 1) }
            }
        }
        absent(key, value, 0)
    }
    fun read(key: String, read: () -> Any?) {
        token.check()
        try { put(key, read()) } catch(t: Exception) { token.check(); cacheable = false; values[key] = null; missing(key, t.message ?: t.javaClass.simpleName) }
    }
    fun result() = AppInfoGroupData(Collections.unmodifiableMap(values), Collections.unmodifiableMap(errors), cacheable)
}
