package com.hewei.hukori.hook

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.PersistableBundle
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.lang.reflect.Method

internal class ApplicationSuspensionControls(private val context: Context, private val access: SystemControlAccess,
    private val user: Int) : InteractionAction() {
    private val pm by lazy { access.service("package", "android.content.pm.IPackageManager").also { owned = it } }
    private var owned: SystemControlAccess.Service? = null
    private val target by lazy { HukoriCallTarget(pm.api, pm.type) }
    private val dialog by lazy { access.type("android.content.pm.SuspendDialogInfo") }
    private val mutate by lazy {
        val prefix = arrayOf(Array<String>::class.java, java.lang.Boolean.TYPE, PersistableBundle::class.java, PersistableBundle::class.java, dialog)
        target.optional("setPackagesSuspendedAsUser", Array<String>::class.java, *prefix, Integer.TYPE, String::class.java, Integer.TYPE, Integer.TYPE)
            ?: target.required("setPackagesSuspendedAsUser", Array<String>::class.java, *prefix, String::class.java, Integer.TYPE)
    }
    private val source by lazy { SuspensionSources(access, pm.api) }
    private val policies by lazy { requireNotNull(context.getSystemService(DevicePolicyManager::class.java)) { "无法核对设备管理策略" } }
    override val valid get() = owned?.valid != false
    private fun set(pkg: String, suspended: Boolean, owner: SuspensionSources.Owner): Boolean {
        val args = mutableListOf<Any?>(arrayOf(pkg), suspended, null, null, null)
        when(mutate.type().parameterCount()) {
            9 -> args.addAll(listOf(0, owner.packageName, owner.user, user))
            7 -> { require(owner.user == user); args.addAll(listOf(owner.packageName, user)) }
            else -> error("挂起签名不匹配")
        }
        val failures = mutate.invokeWithArguments(args) as? Array<*> ?: throw CapabilityUnavailable("挂起接口结果未知")
        return pkg !in failures
    }
    private fun protectionReason(owner: SuspensionSources.Owner): String? {
        if(owner.quarantined) return "保留隔离策略"
        if(owner.packageName == "android") return "保留系统挂起来源"
        val scoped = access.context(context, owner.user)
        val app = try { scoped.packageManager.getApplicationInfo(owner.packageName, 0) }
            catch(_: android.content.pm.PackageManager.NameNotFoundException) { return null }
        if(app.uid % 100000 < 10000 || app.flags and ApplicationInfo.FLAG_PERSISTENT != 0) return "保留系统或持久应用来源"
        val policy = if(owner.user == user) policies else requireNotNull(scoped.getSystemService(DevicePolicyManager::class.java))
        return when {
            policy.isDeviceOwnerApp(owner.packageName) -> "保留设备所有者策略"
            policy.isProfileOwnerApp(owner.packageName) -> "保留工作资料所有者策略"
            policy.activeAdmins.orEmpty().any { it.packageName == owner.packageName } -> "保留活动设备管理器策略"
            else -> null
        }
    }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        mutate
        if(plan.provider == ApplicationServices.UNSUSPEND) source
        return applicationServiceBatch(user, ApplicationServices.packages(plan), token) { pkg, submitted ->
            val app = context.packageManager.getApplicationInfo(pkg, 0)
            require(app.uid / 100000 == user && pkg != "com.hewei.hukori") { "目标用户无效或目标为应弦" }
            if(plan.provider == ApplicationServices.SUSPEND) {
                token.check(); submitted()
                mapOf("status" to if(set(pkg, true, SuspensionSources.Owner("com.hewei.hukori", user, false))) "COMPLETED" else "REJECTED", "packageName" to pkg)
            } else {
                applicationUnsuspendSources(source.read(pkg, user), token, ::protectionReason,
                    remove = { owner -> token.check(); submitted(); set(pkg, false, owner) },
                    finalRead = { source.read(pkg, user) }) + ("packageName" to pkg)
            }
        }
    }
    override fun close() { owned?.close(); owned = null }
}

/** Keep independent source failures and the final state; never retry an uncertain mutation. */
internal fun applicationUnsuspendSources(before: List<SuspensionSources.Owner>, token: RunToken,
    protection: (SuspensionSources.Owner) -> String?, remove: (SuspensionSources.Owner) -> Boolean,
    finalRead: () -> List<SuspensionSources.Owner>): Map<String, Any?> {
    fun identity(owner: SuspensionSources.Owner) = owner.packageName to owner.user
    fun fields(owner: SuspensionSources.Owner): Map<String, Any?> = mapOf(
        "packageName" to owner.packageName, "userId" to owner.user, "quarantined" to owner.quarantined)
    fun failure(error: Throwable, submitted: Boolean): Map<String, Any?> {
        if(error is java.util.concurrent.CancellationException || error is DeadlineExceeded) throw error
        token.check()
        return mapOf("status" to if(error is SecurityException) "REJECTED" else if(submitted) "UNKNOWN" else "FAILED",
            "reason" to (error.message ?: error.javaClass.simpleName).take(512))
    }
    // Validate every source before writes; an unknown policy protects that source only.
    val decisions = before.map { owner ->
        token.check()
        owner to try { protection(owner)?.let { mapOf<String, Any?>("status" to "REJECTED", "reason" to it) } }
        catch(t: Throwable) { failure(t, false) }
    }
    val attempted = ArrayList<String>()
    val results = decisions.map { (owner, blocked) ->
        token.check()
        fields(owner) + (blocked ?: try {
            attempted += owner.packageName
            if(remove(owner)) mapOf("status" to "SUBMITTED")
            else mapOf("status" to "REJECTED", "reason" to "系统未接受解除此来源")
        } catch(t: Throwable) { failure(t, true) })
    }
    val common = mapOf("attemptedSources" to attempted, "sourceResults" to results)
    val remaining = try { token.check(); finalRead() } catch(t: Throwable) {
        val error = failure(t, true)
        return common + mapOf("status" to "UNKNOWN", "finalStateKnown" to false, "reason" to error["reason"])
    }
    val retained = remaining.map(::identity).toSet()
    val removed = before.filter { identity(it) !in retained }
    return common + mapOf("status" to if(remaining.isNotEmpty()) "REJECTED" else if(before.isEmpty()) "NO_OP" else "COMPLETED",
        "finalStateKnown" to true, "partial" to (removed.isNotEmpty() && remaining.isNotEmpty()),
        "removedSources" to removed.map(::fields), "remainingSources" to remaining.map(::fields))
}

/** Snapshots only package suspension owners; mutations always use PackageManager's normal API. */
internal class SuspensionSources(private val access: SystemControlAccess, binder: Any) {
    data class Owner(val packageName: String, val user: Int, val quarantined: Boolean)
    private val pmsType = access.type("com.android.server.pm.PackageManagerService")
    private val pms = if(pmsType.isInstance(binder)) binder else ApplicationMembers.field(binder.javaClass, "this\$0") { it == pmsType }.get(binder)
    private fun type(name: String) = try { access.type(name) } catch(_: ClassNotFoundException) { null }
    private val computerType = type("com.android.server.pm.Computer")
    private val snapshot: Method? = computerType?.let { try { ApplicationMembers.method(pmsType, "snapshotComputer", it) } catch(_: NoSuchMethodException) { null } }
    private val stateType = if(snapshot != null) access.type("com.android.server.pm.pkg.PackageStateInternal") else null
    private val userType = if(snapshot != null) access.type("com.android.server.pm.pkg.PackageUserStateInternal") else access.type("android.content.pm.PackageUserState")
    private val getPackage = if(snapshot != null) ApplicationMembers.method(computerType!!, "getPackageStateInternal", stateType!!, String::class.java) else null
    private val getUser = if(snapshot != null) ApplicationMembers.method(stateType!!, "getUserStateOrDefault", userType, Integer.TYPE)
        else ApplicationMembers.method(access.type("com.android.server.pm.PackageSettingBase"), "readUserState", userType, Integer.TYPE)
    private val paramsType = if(snapshot != null) access.type("com.android.server.utils.WatchedArrayMap") else android.util.ArrayMap::class.java
    private val getParams = if(snapshot != null) ApplicationMembers.method(userType, "getSuspendParams", paramsType) else null
    private val oldParams = if(snapshot == null) try { ApplicationMembers.field(userType, "suspendParams") { it == android.util.ArrayMap::class.java } } catch(_: NoSuchFieldException) { null } else null
    private val oldSuspended = if(snapshot == null && oldParams == null) ApplicationMembers.field(userType, "suspended") { it == java.lang.Boolean.TYPE } else null
    private val oldSuspender = if(oldSuspended != null) ApplicationMembers.field(userType, "suspendingPackage") { it == String::class.java } else null
    private val settingsType = if(snapshot == null) access.type("com.android.server.pm.Settings") else null
    private val settings = settingsType?.let { ApplicationMembers.field(pmsType, "mSettings") { field -> field == it }.get(pms) }
    private val packageSetting = settingsType?.let { ApplicationMembers.method(it, "getPackageLPr", access.type("com.android.server.pm.PackageSetting"), String::class.java) }
    private val legacyLock = if(snapshot == null) try { ApplicationMembers.field(pmsType, "mLock") { !it.isPrimitive }.get(pms) }
        catch(_: NoSuchFieldException) { ApplicationMembers.field(pmsType, "mPackages") { java.util.Map::class.java.isAssignableFrom(it) }.get(pms) } else null
    private val size = ApplicationMembers.method(paramsType, "size", Integer.TYPE)
    private val keyAt = ApplicationMembers.method(paramsType, "keyAt", Any::class.java, Integer.TYPE)
    private val valueAt = ApplicationMembers.method(paramsType, "valueAt", Any::class.java, Integer.TYPE)
    private val userPackage = type("android.content.pm.UserPackage")
    private val ownerPackage = userPackage?.let { ApplicationMembers.field(it, "packageName") { field -> field == String::class.java } }
    private val ownerUser = userPackage?.let { ApplicationMembers.field(it, "userId") { field -> field == Integer.TYPE } }
    private val suspendParams = type("com.android.server.pm.pkg.SuspendParams")
    private val quarantine = suspendParams?.let { try { ApplicationMembers.method(it, "isQuarantined", java.lang.Boolean.TYPE) } catch(_: NoSuchMethodException) { null } }
    private fun owners(state: Any, user: Int): List<Owner> {
        if(oldSuspended != null) return if(oldSuspended.getBoolean(state)) listOf(Owner(oldSuspender!!.get(state) as? String ?: throw CapabilityUnavailable("挂起来源缺失"), user, false)) else emptyList()
        val map = getParams?.let { ApplicationMembers.call(it, state) } ?: oldParams?.get(state) ?: return emptyList()
        val count = ApplicationMembers.call(size, map) as Int; check(count <= 256) { "挂起来源超过预算" }
        return (0 until count).map { index ->
            val key = ApplicationMembers.call(keyAt, map, index) ?: throw CapabilityUnavailable("挂起来源身份缺失")
            val params = ApplicationMembers.call(valueAt, map, index)
            val protected = if(quarantine != null && params != null) ApplicationMembers.call(quarantine, params) as Boolean else false
            if(key is String) Owner(key, user, protected)
            else { check(userPackage?.isInstance(key) == true) { "未知挂起来源类型" }; Owner(ownerPackage!!.get(key) as String, ownerUser!!.getInt(key), protected) }
        }
    }
    fun read(pkg: String, user: Int): List<Owner> {
        if(snapshot != null) {
            val computer = requireNotNull(ApplicationMembers.call(snapshot, pms))
            val state = ApplicationMembers.call(getPackage!!, computer, pkg) ?: throw CapabilityUnavailable("目标应用不存在")
            return owners(requireNotNull(ApplicationMembers.call(getUser, state, user)), user)
        }
        return synchronized(requireNotNull(legacyLock)) {
            val state = ApplicationMembers.call(packageSetting!!, requireNotNull(settings), pkg) ?: throw CapabilityUnavailable("目标应用不存在")
            owners(requireNotNull(ApplicationMembers.call(getUser, state, user)), user)
        }
    }
}
