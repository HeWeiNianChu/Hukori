package com.hewei.hukori.hook

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Process
import android.os.UserHandle
import com.hewei.hukori.model.ApplicationActions
import com.hewei.hukori.model.DeviceAppControls as D
import com.hewei.hukori.model.ResolvedApplicationPackages
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.RunToken
import com.hewei.hukori.runtime.HukoriMethodContracts

/** Borrowed service handles belong to ApplicationControls' per-user binding. */
internal class ApplicationManagementControls(
    private val context: Context,
    private val user: Int,
    private val access: SystemControlAccess,
    packageService: () -> SystemControlAccess.Service,
    usageService: () -> SystemControlAccess.Service,
    private val eligible: (String) -> ApplicationInfo
) {
    private val pm by lazy { packageService().let { HukoriCallTarget(it.api, it.type) } }
    private val usageBinding by lazy(usageService)
    private val usage by lazy { HukoriCallTarget(usageBinding.api, usageBinding.type) }
    private val setting by lazy { pm.required("getApplicationEnabledSetting", Integer.TYPE, String::class.java, Integer.TYPE) }
    private val change by lazy {
        pm.required("setApplicationEnabledSetting", Void.TYPE, String::class.java, Integer.TYPE, Integer.TYPE, Integer.TYPE, String::class.java)
    }
    private val inactive by lazy {
        usage.optional("isAppInactive", java.lang.Boolean.TYPE, String::class.java, Integer.TYPE, String::class.java)?.let {
            SystemControlAccess.fixed(it, 2, context.packageName)
        } ?: usage.required("isAppInactive", java.lang.Boolean.TYPE, String::class.java, Integer.TYPE)
    }
    private val submitStandby by lazy {
        // System-server calls its published local service. The public Binder entry checks a remote caller.
        val type = try { access.type("com.android.server.usage.AppStandbyInternal") } catch (_: ClassNotFoundException) { null }
        val local = type?.let { access.type("com.android.server.LocalServices").getMethod("getService", Class::class.java).invoke(null, it) }
        when {
            local != null -> HukoriCallTarget(local, requireNotNull(type)).required("setAppIdleAsync", Void.TYPE, String::class.java, java.lang.Boolean.TYPE, Integer.TYPE)
            usageBinding.binder !is Binder -> usage.required("setAppInactive", Void.TYPE, String::class.java, java.lang.Boolean.TYPE, Integer.TYPE)
            else -> {
                // Android 10 owns the controller in UsageStatsService. Use only the exact local
                // service implementation after execute() checks the system identity and permissions.
                val owner = access.type("com.android.server.usage.UsageStatsService")
                val binder = access.type("com.android.server.usage.UsageStatsService\$BinderService")
                val controller = access.type("com.android.server.usage.AppStandbyController")
                val published = usageBinding.api
                if (!binder.isInstance(published)) throw CapabilityUnavailable("无法确认本地待机服务归属")
                val outer = ApplicationMembers.field(binder, "this\$0") { it == owner }.get(published)
                val instance = requireNotNull(ApplicationMembers.field(owner, "mAppStandby") { it == controller }.get(outer))
                val method = ApplicationMembers.method(controller, "setAppIdleAsync", Void.TYPE, String::class.java, java.lang.Boolean.TYPE, Integer.TYPE)
                HukoriMethodContracts.bind(instance, method)
            }
        }
    }
    @Suppress("DEPRECATION")
    private fun installed(pkg: String): ApplicationInfo {
        val app = try { context.packageManager.getApplicationInfo(pkg, PackageManager.MATCH_DISABLED_COMPONENTS) }
            catch (e: PackageManager.NameNotFoundException) { throw CapabilityUnavailable("当前用户未安装应用 $pkg", e) }
        if (app.packageName != pkg || app.uid / 100000 != user || app.flags and ApplicationInfo.FLAG_INSTALLED == 0) {
            throw CapabilityUnavailable("无法确认当前用户的应用身份")
        }
        return app
    }
    private fun frozen(pkg: String, app: ApplicationInfo): Boolean = when (setting.invokeWithArguments(pkg, user)) {
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> !app.enabled
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> false
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> true
        else -> throw CapabilityUnavailable("应用启用状态未知")
    }
    fun read(plan: SystemControlPlan, token: RunToken): Boolean {
        token.check()
        val pkg = plan.text("packageName")
        val app = installed(pkg)
        if (plan.provider == D.FROZEN) return frozen(pkg, app)
        // isAppInactive may silently return false to an untrusted caller.
        check(Binder.getCallingUid() == Process.SYSTEM_UID && context.packageName == "android") { "无法确认系统待机查询身份" }
        if (pkg == context.packageName && app.uid != Binder.getCallingUid()) throw CapabilityUnavailable("目标用户的系统包身份不匹配")
        return inactive.invokeWithArguments(pkg, user) as Boolean
    }
    fun execute(plan: SystemControlPlan, token: RunToken): Any = applicationServiceBatch(
        user,
        (plan.content as? ResolvedApplicationPackages)?.packages ?: ApplicationActions.packages(plan.text("packages")),
        token,
    ) { pkg, submitted ->
        val app = eligible(pkg)
        if (plan.provider == D.STANDBY) {
            if (Process.myUid() != Process.SYSTEM_UID || Binder.getCallingUid() != Process.SYSTEM_UID ||
                context.checkSelfPermission("android.permission.CHANGE_APP_IDLE_STATE") != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("缺少系统应用待机权限")
            }
            if (UserHandle.getUserHandleForUid(app.uid) != Process.myUserHandle() &&
                context.checkSelfPermission("android.permission.INTERACT_ACROSS_USERS_FULL") != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("缺少跨用户应用待机权限")
            }
            val call = submitStandby
            token.check()
            submitted()
            call.invokeWithArguments(pkg, true, user)
            mapOf("status" to "SUBMITTED")
        } else {
            val freeze = plan.provider == D.FREEZE
            if (frozen(pkg, app) == freeze) return@applicationServiceBatch mapOf("status" to "NO_OP")
            val desired = if (freeze) PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER else PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            val call = change
            token.check()
            submitted()
            call.invokeWithArguments(pkg, desired, 0, user, context.packageName)
            val after = installed(pkg)
            val confirmed = app.uid == after.uid && frozen(pkg, after) == freeze
            mapOf("status" to if (confirmed) "COMPLETED" else "UNKNOWN", "requestedFrozen" to freeze)
        }
    }
}
