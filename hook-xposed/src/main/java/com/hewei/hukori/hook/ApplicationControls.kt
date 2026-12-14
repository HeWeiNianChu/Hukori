package com.hewei.hukori.hook

import android.app.ActivityManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioPlaybackConfiguration
import android.os.*
import android.telecom.TelecomManager
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodInfo
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** One binding per user/domain, owned by SystemControlController's prepared + in-flight leases. */
internal class ApplicationControls(private val context: Context, private val access: SystemControlAccess, private val user: Int,
    private val sessions: ApplicationSwitchSessions, private val applicationSetPackages: (Collection<String>,Int,Int,()->Unit) -> List<String>) : InteractionAction() {
    private val services = java.util.concurrent.CopyOnWriteArrayList<SystemControlAccess.Service>()
    private fun own(service: SystemControlAccess.Service) = service.also { services += it }
    private val am by lazy { own(access.service("activity", "android.app.IActivityManager")) }
    private val target by lazy { HukoriCallTarget(am.api, am.type) }
    private val tasks by lazy { ApplicationTaskAccess(access, am, ::own) }
    private val recentCardAccess by lazy {
        val service = tasks.service
        if (service.api !is Binder || service.type.name != "android.app.IActivityTaskManager") null
        else try { RecentCardAccess(access, service) } catch (_: ReflectiveOperationException) { null }
    }
    private val activities by lazy { ApplicationActivityAccess(access, tasks.service) }
    private val force by lazy { target.required("forceStopPackage", Void.TYPE, String::class.java, Integer.TYPE) }
    private val processes by lazy { target.required("getRunningAppProcesses", List::class.java) }
    private val runningServices by lazy { target.required("getServices", List::class.java, Integer.TYPE, Integer.TYPE) }
    private val observerType by lazy { access.type("android.content.pm.IPackageDataObserver") }
    private val observerContract by lazy { PackageDataCallback.Contract(access, observerType) }
    private val clearData by lazy { target.required("clearApplicationUserData", java.lang.Boolean.TYPE, String::class.java,
        java.lang.Boolean.TYPE, observerType, Integer.TYPE) }
    private val pm by lazy { own(access.service("package", "android.content.pm.IPackageManager")) }
    private val usages by lazy { own(access.service("usagestats", "android.app.usage.IUsageStatsManager")) }
    private val management by lazy { ApplicationManagementControls(context, user, access, { pm }, { usages }, ::eligible) }
    private val clearCache by lazy { HukoriCallTarget(pm.api, pm.type).required("deleteApplicationCacheFilesAsUser", Void.TYPE,
        String::class.java, Integer.TYPE, observerType) }
    private val audio by lazy { own(access.service("audio", "android.media.IAudioService")) }
    private val playback by lazy { HukoriCallTarget(audio.api, audio.type).required("getActivePlaybackConfigurations", List::class.java) }
    private val playerUid by lazy { ApplicationMembers.method(AudioPlaybackConfiguration::class.java, "getClientUid", Integer.TYPE) }
    private val playerActive by lazy { ApplicationMembers.method(AudioPlaybackConfiguration::class.java, "isActive", java.lang.Boolean.TYPE) }
    private val inputs by lazy { ApplicationInputMethods(requireNotNull(context.getSystemService(InputMethodManager::class.java))) }
    private val audioMode by lazy { AudioModeOwner(access, audio) }
    override val valid get() = services.all { it.valid }
    private fun info(pkg: String): ApplicationInfo = context.packageManager.getApplicationInfo(pkg, 0)
    private fun essential(app: ApplicationInfo) = app.uid % 100000 < 10000 || app.flags and ApplicationInfo.FLAG_PERSISTENT != 0 ||
        app.packageName in setOf("android", "com.android.systemui", "com.hewei.hukori")
    private fun essentialUid(app: ApplicationInfo): Boolean {
        if(essential(app)) return true
        val packages = requireNotNull(context.packageManager.getPackagesForUid(app.uid)) { "无法确认共享 UID 保护" }
        check(packages.size <= ApplicationActions.MAX_PACKAGES) { "共享 UID 应用数超出预算" }
        require(app.packageName in packages) { "共享 UID 身份不完整" }
        return packages.any { essential(info(it)) }
    }
    private fun eligible(pkg: String): ApplicationInfo = info(pkg).also {
        require(it.uid / 100000 == user) { "目标应用不属于当前执行用户" }
        require(!essentialUid(it)) { "保留应弦、必要系统组件及共享 UID 应用" }
    }
    internal fun verifyForeground(before: ApplicationTaskAccess.Foreground) {
        require(before.user == user) { "焦点应用不属于当前执行用户" }
        val app = eligible(before.component.packageName)
        require(before.uid == app.uid) { "焦点应用身份已变化，未提交强行停止" }
        val packages = requireNotNull(context.packageManager.getPackagesForUid(app.uid)) { "无法确认桌面共享 UID 保护" }
        require(packages.isNotEmpty() && packages.size <= ApplicationActions.MAX_PACKAGES && app.packageName in packages) { "前台应用共享 UID 身份不完整" }
        val launchers = launcherPackages()
        require(packages.none { it in launchers }) { "保留桌面及其共享 UID 应用" }
    }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        token.check()
        return when(plan.provider) {
            in DeviceAppControls.packageChanges -> management.execute(plan, token)
            DeviceAppControls.REMOVE_TASKS -> removeCards(plan, token)
            SystemStateCapabilities.STOP -> {
                val call = force
                val stopped = SystemStateRuntime.stopForeground<ApplicationTaskAccess.Foreground>(
                    tasks::foreground, ::verifyForeground, token::check) { call.invokeWithArguments(it.component.packageName, user) }
                mapOf("status" to "SUBMITTED", "packageName" to stopped.component.packageName, "userId" to user)
            }
            ApplicationActions.FORCE_STOP -> {
                force
                batch(plan, token) { pkg, submitted -> eligible(pkg); token.check(); submitted(); force.invokeWithArguments(pkg, user); "SUBMITTED" }
            }
            ApplicationActions.CLEAR_DATA, ApplicationActions.CLEAR_CACHE -> {
                val data = plan.provider == ApplicationActions.CLEAR_DATA
                val call = if(data) clearData else clearCache
                val contract = observerContract
                batch(plan, token) { pkg, submitted ->
                    eligible(pkg)
                    val callback = PackageDataCallback(contract, pkg)
                    try {
                        token.check()
                        submitted()
                        val accepted = if(data) call.invokeWithArguments(pkg, false, callback.api, user) else {
                            call.invokeWithArguments(pkg, user, callback.api); true
                        }
                        if(accepted == false) "REJECTED" else {
                            val success = try { token.awaitCompletion(callback.future, TimeUnit.SECONDS.toNanos(60)) }
                            catch(_: java.util.concurrent.TimeoutException) { return@batch "UNKNOWN" }
                            if(success) "COMPLETED" else "FAILED"
                        }
                    } finally { callback.close() }
                }
            }
            ApplicationActions.FINISH_ACTIVITY -> finish(plan, token)
            ApplicationActions.CLEAR_BACKGROUND -> clearBackground(plan, token)
            in ApplicationActions.switching -> switch(plan.provider == ApplicationActions.PREVIOUS, token)
            else -> error("未知应用动作")
        }
    }
    override fun sampleKey(plan: SystemControlPlan): Any = when (plan.provider) {
        DeviceAppControls.HAS_TASK -> DeviceAppControls.HAS_TASK
        else -> plan.provider to plan.text("packageName")
    }
    override fun read(plan: SystemControlPlan, token: RunToken): Any = when (plan.provider) {
        DeviceAppControls.HAS_TASK -> { token.check(); recentCards() }
        else -> management.read(plan, token)
    }
    override fun matches(plan: SystemControlPlan, value: Any): Boolean = if (plan.provider == DeviceAppControls.HAS_TASK)
        plan.state((value as ApplicationTaskAccess.Cards).contains(plan.text("packageName"))) else plan.state(value as Boolean)

    private fun recentCards(): ApplicationTaskAccess.Cards {
        val users = requireNotNull(context.getSystemService(UserManager::class.java))
        if (!users.isUserUnlocked) throw CapabilityUnavailable("执行用户尚未解锁，无法读取完整最近任务")
        return tasks.cards(user)
    }

    private fun removeCards(plan: SystemControlPlan, token: RunToken): Any {
        val all = plan.text("scope") == "ALL"
        val field = if (all) "excludedPackages" else "packages"
        val packages = ((plan.content as? ResolvedApplicationPackages)?.packages ?: ApplicationActions.packages(plan.text(field), allowEmpty = all)).toSet()
        val keepVisible = all && plan.text("keepVisible") == "ON"
        val initial = recentCards()
        check(initial.complete) { "最近任务快照不完整，无法安全移除" }
        val candidates = initial.rows.filter { card -> if (all) card.packageName !in packages else card.packageName in packages }
        if (candidates.isEmpty()) return ApplicationActionResults.finish(user, emptyList())
        tasks.prepareRemove()
        val guard = recentCardAccess
        val visible = if (keepVisible) activities.visibleTargets(user) else null
        val items = ArrayList<Map<String, Any?>>()
        fun record(row: Map<String, Any?>) {
            token.applicationBatchCompleted(user, row)
            items.add(row)
        }
        for (card in candidates) {
            token.check()
            val identity = mapOf("taskId" to card.id, "packageName" to card.packageName)
            var submitted = false
            try {
                if (visible?.contains(card) == true) { record(identity + ("status" to "PRESERVED")); continue }
                val app = info(card.packageName)
                if (app.uid / 100000 != user || essentialUid(app)) { record(identity + ("status" to "PRESERVED")); continue }
                val state = if (guard != null) guard.check(card, user, app.uid, keepVisible) else {
                    val current = recentCards()
                    check(current.complete) { "复核最近任务时快照不完整" }
                    when {
                        card !in current.rows -> RecentCardAccess.Guard.ABSENT
                        keepVisible -> RecentCardAccess.Guard.CHECK_ACTIVITIES
                        else -> RecentCardAccess.Guard.ELIGIBLE
                    }
                }
                if (state == RecentCardAccess.Guard.ABSENT) { record(identity + ("status" to "ABSENT")); continue }
                if (state == RecentCardAccess.Guard.VISIBLE || state == RecentCardAccess.Guard.CHECK_ACTIVITIES && activities.visibleTargets(user).contains(card)) {
                    record(identity + ("status" to "PRESERVED")); continue
                }
                token.check()
                token.applicationBatchSubmitting(user, identity)
                submitted = true
                record(identity + ("status" to if (tasks.remove(card.id)) "COMPLETED" else "REJECTED"))
            } catch (error: Exception) {
                token.check()
                record(identity + mapOf("status" to if (submitted) "UNKNOWN" else "FAILED", "reason" to (error.message ?: error.javaClass.simpleName).take(512)))
                break
            }
        }
        return ApplicationActionResults.finish(user, items)
    }
    private fun expandedPackages(plan:SystemControlPlan, token:RunToken, packagesKey:String, setIdsKey:String, allowEmpty:Boolean,
        maxPackages:Int=ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS):List<String> {
        (plan.content as? ResolvedApplicationPackages)?.let { return it.packages }
        val explicit=ApplicationActions.packages(plan.text(packagesKey),allowEmpty=true)
        val setIds=ApplicationActions.setIds(plan.text(setIdsKey))
        val fromSets=if(setIds.isEmpty())emptyList() else applicationSetPackages(setIds,user,maxPackages) { token.check() }
        val packages=(explicit+fromSets).distinct()
        require(packages.size<=maxPackages) { "应用与应用集合计 ${packages.size} 个，超过 $maxPackages 个上限" }
        require(allowEmpty || packages.isNotEmpty()) { "请选择应用或应用集" }
        packages.forEach { require(ApplicationActions.validPackage(it)) { "无效应用包名：$it" } }
        return packages
    }
    private fun batch(plan: SystemControlPlan, token: RunToken, operation: (String, () -> Unit) -> String): Any {
        val targets=expandedPackages(plan,token,"packages","applicationSetIds",allowEmpty=false)
        // Resolve the complete bounded target list before side effects, then preserve the existing
        // per-package result contract for unavailable or protected applications.
        val items = targets.map { pkg ->
            token.check()
            var submitted = false
            try { mapOf("packageName" to pkg, "status" to operation(pkg) { submitted = true }) }
            catch(t: Throwable) { token.check(); mapOf("packageName" to pkg, "status" to if(submitted) "UNKNOWN" else "FAILED", "reason" to (t.message ?: t.javaClass.simpleName).take(512)) }
        }
        return ApplicationActionResults.finish(user, items)
    }
    private fun finish(plan: SystemControlPlan, token: RunToken): Any {
        val pkg = plan.text("packageName"); eligible(pkg); tasks.prepareFinish()
        val name = ApplicationActions.componentClass(pkg, plan.text("activityClass"))
        val recent = tasks.recent(user).mapIndexed { index, row -> row.id to index }.toMap()
        val matches = activities.snapshot().filter { it.user == user && it.packageName == pkg && it.className == name }
            .sortedWith(compareByDescending<ApplicationActivity> { it.visible }.thenBy { recent[it.task] ?: Int.MAX_VALUE })
        val selected = if(plan.text("selection") == "ALL") matches else matches.take(1)
        val items = selected.map { row ->
            token.check()
            try { mapOf("packageName" to pkg, "activityClass" to name, "taskId" to row.task,
                "status" to if(tasks.finish(row.token)) "SUBMITTED" else "REJECTED") }
            catch(t: Throwable) { token.check(); mapOf("packageName" to pkg, "activityClass" to name, "taskId" to row.task,
                "status" to "UNKNOWN", "reason" to (t.message ?: t.javaClass.simpleName).take(512)) }
        }
        return ApplicationActionResults.finish(user, items)
    }
    private fun launcherPackages(): Set<String> = context.packageManager.queryIntentActivities(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
        .map { it.activityInfo.packageName }.toSet()
    private fun switch(previous: Boolean, token: RunToken): Any {
        tasks.prepareStart()
        val display = tasks.focusedDisplay()
        val excluded = launcherPackages() + setOf("android", "com.android.systemui")
        val recent = tasks.recent(user).filter { it.packageName !in excluded }
        val current = tasks.running().firstOrNull { it.user == user && it.display == display }?.id ?: -1
        val selection = sessions.choose(user, display, current, recent, previous)
        val next = selection.target ?: return mapOf("status" to "NO_OP", "userId" to user, "displayId" to display)
        token.check()
        val result = tasks.start(next.id, display)
        check(result in 0..99) { "系统拒绝切换任务：$result" }
        sessions.submitted(selection)
        return mapOf("status" to "SUBMITTED", "userId" to user, "displayId" to display, "taskId" to next.id, "packageName" to next.packageName)
    }
    private fun processSnapshot(): List<ActivityManager.RunningAppProcessInfo> {
        val raw = processes.invokeWithArguments() as? List<*> ?: throw CapabilityUnavailable("无法读取运行应用，未执行清理")
        check(raw.size < 4096) { "运行进程超出预算，未执行清理" }
        return raw.map { it as ActivityManager.RunningAppProcessInfo }.filter { it.uid / 100000 == user }
    }
    private data class Protected(val reasons: Map<String, String>, val uids: Set<Int>)
    private fun protection(plan: SystemControlPlan, running: List<ActivityManager.RunningAppProcessInfo>, excluded: List<String>): Protected {
        val reasons = LinkedHashMap<String, String>()
        val uids = HashSet<Int>()
        fun preserve(pkg: String, reason: String) { reasons.putIfAbsent(pkg, reason) }
        excluded.forEach { preserve(it, "排除列表") }
        activities.snapshot().filter { it.user == user && it.visible }.forEach { preserve(it.packageName, "可见前台") }
        running.filter { it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            it.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE }.forEach { process ->
            uids += process.uid; process.pkgList.orEmpty().forEach { preserve(it, "可见前台进程") }
        }
        launcherPackages().forEach { preserve(it, "桌面") }
        // The no-argument wrapper uses the process user on several Android versions.
        inputs.enabled(user).forEach { preserve(it.packageName, "已启用输入法") }
        val policy = requireNotNull(context.getSystemService(DevicePolicyManager::class.java))
        policy.activeAdmins.orEmpty().forEach { preserve(it.packageName, "设备管理组件") }
        preserve("com.hewei.hukori", "应弦")
        if(plan.text("keepAudio") == "YES") {
            val rows = playback.invokeWithArguments() as? List<*> ?: throw CapabilityUnavailable("无法确认音频播放保护")
            check(rows.size <= 4096) { "音频列表超出预算" }
            rows.forEach { row ->
                val player = row as AudioPlaybackConfiguration
                if(ApplicationMembers.call(playerActive, player) == true) uids += ApplicationMembers.call(playerUid, player) as Int
            }
        }
        if(plan.text("keepCalls") == "YES") {
            audioMode.uid(running)?.let(uids::add)
            val telecom = requireNotNull(context.getSystemService(TelecomManager::class.java))
            // System-server read; a permission denial propagates before any application is cleared.
            @android.annotation.SuppressLint("MissingPermission")
            val inCall = telecom.isInCall
            if(inCall) telecom.defaultDialerPackage?.let { preserve(it, "通话应用") }
        }
        if(plan.text("keepForegroundServices") == "YES") {
            val rows = runningServices.invokeWithArguments(4096, 0) as? List<*> ?: throw CapabilityUnavailable("无法确认前台服务保护")
            check(rows.size < 4096) { "服务列表超出预算" }
            rows.forEach { row -> val service = row as ActivityManager.RunningServiceInfo
                if(service.foreground && service.uid / 100000 == user) { uids += service.uid; preserve(service.service.packageName, "前台服务") }
            }
        }
        reasons.keys.forEach { pkg -> try { uids += info(pkg).uid } catch(_: PackageManager.NameNotFoundException) { /* stale exclusion */ } }
        return Protected(reasons, uids)
    }
    private fun clearBackground(plan: SystemControlPlan, token: RunToken): Any {
        val excluded=expandedPackages(plan,token,"excludedPackages","excludedApplicationSetIds",allowEmpty=true,
            maxPackages=ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS)
        force; tasks.prepareRemove()
        val recent = tasks.recent(user)
        val running = processSnapshot()
        val candidates = (recent.map { it.packageName } + running.flatMap { it.pkgList?.toList().orEmpty() }).distinct()
        check(candidates.size <= ApplicationActions.MAX_PACKAGES) { "后台应用超过256个，未执行清理" }
        // Fully validate requested protection sources before the first mutation.
        var protected = protection(plan, running, excluded)
        val items = ArrayList<Map<String, Any?>>()
        for(pkg in candidates) {
            token.check()
            var submitted = false
            val removed = ArrayList<Map<String, Any?>>()
            try {
                val app = try { info(pkg) } catch(_: PackageManager.NameNotFoundException) {
                    items += mapOf("packageName" to pkg, "status" to "SKIPPED", "reason" to "应用已移除"); continue
                }
                check(app.uid / 100000 == user) { "目标应用不属于当前执行用户" }
                var reason = protected.reasons[pkg] ?: when {
                    essentialUid(app) -> "必要系统组件"
                    app.uid in protected.uids -> "受保护应用或共享 UID"
                    else -> null
                }
                if(reason == null) {
                    // Recheck at the next requested mutation; failures retain earlier target results.
                    protected = protection(plan, processSnapshot(), excluded)
                    reason = protected.reasons[pkg] ?: if(app.uid in protected.uids) "受保护应用或共享 UID" else null
                }
                if(reason != null) { items += mapOf("packageName" to pkg, "status" to "SKIPPED", "reason" to reason); continue }
                token.check(); submitted = true; force.invokeWithArguments(pkg, user)
                val remaining = tasks.recent(user).associateBy { it.id }
                for(task in recent.filter { it.packageName == pkg }) {
                    token.check()
                    val fresh = protection(plan, processSnapshot(), excluded)
                    val becameProtected = fresh.reasons[pkg] ?: if(app.uid in fresh.uids) "受保护应用或共享 UID" else null
                    if(becameProtected != null) {
                        removed += mapOf("taskId" to task.id, "status" to "SKIPPED", "reason" to becameProtected)
                        continue
                    }
                    val status = if(remaining[task.id]?.packageName != pkg) "ABSENT" else if(tasks.remove(task.id)) "REMOVED"
                        else if(tasks.recent(user).none { it.id == task.id && it.packageName == pkg }) "ABSENT" else "REJECTED"
                    removed += mapOf("taskId" to task.id, "status" to status)
                }
                items += mapOf("packageName" to pkg, "status" to if(removed.any { it["status"] == "REJECTED" }) "REJECTED" else "SUBMITTED", "tasks" to removed)
            } catch(t: Throwable) {
                token.check()
                items += mapOf("packageName" to pkg, "status" to if(submitted) "UNKNOWN" else "FAILED", "tasks" to removed,
                    "reason" to (t.message ?: t.javaClass.simpleName).take(512))
                // A failed protection read stops the batch; no later candidate uses a stale snapshot.
                break
            }
        }
        return ApplicationActionResults.finish(user, items)
    }
    override fun close() {
        var failure: Throwable? = null
        services.toList().asReversed().forEach { service -> try { service.close(); services.remove(service) }
            catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) } }
        failure?.let { throw it }
    }
}

/** The callback holds only a detachable future. A timed-out remote request cannot retain a rule. */
internal class PackageDataCallback(contract: Contract, private val expected: String) : AutoCloseable {
    class Contract(access: SystemControlAccess, val type: Class<*>) {
        val transaction = ApplicationMembers.field(access.type("android.content.pm.IPackageDataObserver\$Stub"), "TRANSACTION_onRemoveCompleted", static = true) { it == Integer.TYPE }.getInt(null)
        init { ApplicationMembers.method(type, "onRemoveCompleted", Void.TYPE, String::class.java, java.lang.Boolean.TYPE) }
    }
    val future = CompletableFuture<Boolean>()
    private val destination = AtomicReference<CompletableFuture<Boolean>?>(future)
    private fun deliver(pkg: String?, success: Boolean) { if(pkg == expected) destination.getAndSet(null)?.complete(success) }
    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if(code == INTERFACE_TRANSACTION) { reply?.writeString(contract.type.name); return true }
            if(code != contract.transaction) return super.onTransact(code, data, reply, flags)
            data.enforceInterface(contract.type.name)
            deliver(data.readString(), data.readInt() != 0)
            return true
        }
    }
    val api: Any = Proxy.newProxyInstance(contract.type.classLoader, arrayOf(contract.type)) { proxy, method, args ->
        when(method.name) {
            "asBinder" -> binder
            "onRemoveCompleted" -> { deliver(args?.get(0) as? String, args?.get(1) == true); null }
            "equals" -> proxy === args?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "HukoriPackageDataObserver"
            else -> error("未知包回执接口")
        }
    }.also { binder.attachInterface(it as IInterface, contract.type.name) }
    override fun close() { destination.set(null) }
}

/** Reads the mode owner under AudioService's documented mode lock, including legacy PID owners. */
private class AudioModeOwner(access: SystemControlAccess, service: SystemControlAccess.Service) {
    private val type = access.type("com.android.server.audio.AudioService")
    private val receiver = service.api.also { check(type.isInstance(it)) { "无法确认本地通话音频来源" } }
    private val broker = ApplicationMembers.field(type, "mDeviceBroker") { it == access.type("com.android.server.audio.AudioDeviceBroker") }.get(receiver)
    private val lock = ApplicationMembers.field(broker.javaClass, "mSetModeLock") { it == Any::class.java }.get(broker)
    private val uid = try { ApplicationMembers.method(type, "getModeOwnerUid", Integer.TYPE) } catch(_: NoSuchMethodException) { null }
    private val handlerType = if(uid == null) try { access.type("com.android.server.audio.AudioService\$SetModeDeathHandler") }
        catch(_: ClassNotFoundException) { null } else null
    private val handler = handlerType?.let { try { ApplicationMembers.method(type, "getAudioModeOwnerHandler", it) }
        catch(_: NoSuchMethodException) { null } }
    private val handlerUid = if(handler != null) ApplicationMembers.method(handlerType!!, "getUid", Integer.TYPE) else null
    private val pid = if(uid == null && handler == null) ApplicationMembers.method(type, "getModeOwnerPid", Integer.TYPE) else null
    fun uid(processes: List<ActivityManager.RunningAppProcessInfo>): Int? = synchronized(lock) {
        if(uid != null) (ApplicationMembers.call(uid, receiver) as Int).takeIf { it > 0 }
        else if(handler != null) ApplicationMembers.call(handler, receiver)?.let { (ApplicationMembers.call(handlerUid!!, it) as Int).takeIf { value -> value > 0 } }
        else (ApplicationMembers.call(pid!!, receiver) as Int).takeIf { it > 0 }?.let { owner ->
            processes.firstOrNull { it.pid == owner }?.uid ?: throw CapabilityUnavailable("无法确认通话进程所属应用")
        }
    }
}

/** Prepared explicit-user wrapper; handles the int to UserHandle signature migration. */
internal class ApplicationInputMethods(private val receiver: Any) {
    private val integer = try { ApplicationMembers.method(receiver.javaClass, "getEnabledInputMethodListAsUser", List::class.java, Integer.TYPE) }
        catch(_: NoSuchMethodException) { null }
    private val handle = if(integer == null) ApplicationMembers.method(receiver.javaClass, "getEnabledInputMethodListAsUser", List::class.java, UserHandle::class.java) else null
    fun enabled(user: Int): List<InputMethodInfo> {
        require(user >= 0)
        val result = if(integer != null) ApplicationMembers.call(integer, receiver, user)
            else ApplicationMembers.call(handle!!, receiver, UserHandle.getUserHandleForUid(Math.multiplyExact(user, 100000)))
        val list = result as? List<*> ?: throw CapabilityUnavailable("无法确认输入法保护")
        check(list.size <= 4096) { "输入法列表超出预算" }
        return list.map { it as InputMethodInfo }
    }
}
