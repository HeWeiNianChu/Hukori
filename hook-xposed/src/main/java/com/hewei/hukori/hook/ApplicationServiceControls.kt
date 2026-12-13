package com.hewei.hukori.hook

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.UserHandle
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*

/** User-scoped Intent preparation and submission, preserving framework permission/result checks. */
internal class ApplicationIntentControls(private val context: Context, private val selected: Int, private val access: SystemControlAccess) : InteractionAction() {
    private var ownedWindow: SystemControlAccess.Service? = null
    private val window by lazy { ApplicationWindowSnapshot(access, access.service("window", "android.view.IWindowManager").also { ownedWindow = it }) }
    override val valid get() = ownedWindow?.valid != false
    override fun close() { ownedWindow?.close(); ownedWindow = null }
    private val user = UserHandle.getUserHandleForUid(selected * 100000)
    private val target = HukoriCallTarget(context, Context::class.java)
    private val launch by lazy { target.optional("startActivitiesAsUser", Integer.TYPE, Array<Intent>::class.java, Bundle::class.java, UserHandle::class.java)
        ?: target.required("startActivitiesAsUser", Void.TYPE, Array<Intent>::class.java, Bundle::class.java, UserHandle::class.java) }
    private val start by lazy { target.required("startServiceAsUser", ComponentName::class.java, Intent::class.java, UserHandle::class.java) }
    private val foreground by lazy { target.required("startForegroundServiceAsUser", ComponentName::class.java, Intent::class.java, UserHandle::class.java) }
    private val stop by lazy { target.required("stopServiceAsUser", java.lang.Boolean.TYPE, Intent::class.java, UserHandle::class.java) }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        if(plan.provider == ApplicationServices.STOP_SERVICE) {
            val call = stop
            return applicationServiceBatch(selected, ApplicationServices.lines(plan.text("components")), token) { raw, submitted ->
                val target = ApplicationServices.component(raw)
                val intent = Intent().setComponent(ComponentName(target.packageName, target.className))
                token.check(); submitted()
                mapOf("status" to if(call.invokeWithArguments(intent, user) == true) "SUBMITTED" else "NO_OP")
            }
        }
        val spec = plan.content as? ApplicationIntent ?: throw CapabilityUnavailable("Intent 配置未完成解析")
        val intent = createIntent(spec)
        val call = when(plan.provider) { ApplicationServices.START_ACTIVITY -> launch
            ApplicationServices.START_SERVICE -> if(plan.text("mode") == "FOREGROUND") foreground else start
            else -> error("不是 Intent 动作") }
        val options = if(plan.provider == ApplicationServices.START_ACTIVITY)
            android.app.ActivityOptions.makeBasic().setLaunchDisplayId(window.withDisplay { it }).toBundle() else null
        return applicationServiceBatch(selected, listOf(spec.component?.flattened ?: spec.action), token) { _, submitted ->
            if(plan.provider == ApplicationServices.START_ACTIVITY) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            token.check(); submitted()
            val result = if(plan.provider == ApplicationServices.START_ACTIVITY) call.invokeWithArguments(arrayOf(intent), options, user)
                else call.invokeWithArguments(intent, user)
            when {
                result is Int && (result < 0 || result >= 100) -> mapOf("status" to "REJECTED", "resultCode" to result)
                plan.provider == ApplicationServices.START_SERVICE && result == null -> mapOf("status" to "REJECTED", "reason" to "服务组件未找到")
                else -> mapOf("status" to "SUBMITTED")
            }
        }
    }
    companion object {
        fun createIntent(spec: ApplicationIntent): Intent = Intent().apply {
            spec.component?.let { component = ComponentName(it.packageName, it.className) }
            if(spec.action.isNotBlank()) action = spec.action
            setDataAndType(spec.data.takeIf(String::isNotBlank)?.let(Uri::parse), spec.mime.takeIf(String::isNotBlank))
            spec.categories.forEach(::addCategory); flags = spec.flags
            spec.extras.forEach { (key, value) -> when(value) {
                is String -> putExtra(key, value); is Boolean -> putExtra(key, value); is Int -> putExtra(key, value)
                is Long -> putExtra(key, value); is Float -> putExtra(key, value); is Double -> putExtra(key, value)
                is BooleanArray -> putExtra(key, value); is IntArray -> putExtra(key, value); is LongArray -> putExtra(key, value)
                is FloatArray -> putExtra(key, value); is DoubleArray -> putExtra(key, value)
                is Array<*> -> { require(value.all { it is String }); putExtra(key, value.map { it as String }.toTypedArray()) }
                else -> error("不支持的 Extra 类型")
            } }
        }
    }
}

internal fun applicationServiceBatch(user: Int, targets: List<String>, token: RunToken,
    work: (String, () -> Unit) -> Map<String, Any?>): Any {
    val items = targets.map { target ->
        token.check()
        var submitted = false
        val identity = mapOf("target" to target)
        val row = try {
            identity + work(target) {
                token.applicationBatchSubmitting(user, identity)
                submitted = true
            }
        } catch (error: Throwable) {
            token.check()
            val status = when {
                error is SecurityException || error is android.content.ActivityNotFoundException -> "REJECTED"
                submitted -> "UNKNOWN"
                else -> "FAILED"
            }
            identity + mapOf("status" to status, "reason" to (error.message ?: error.javaClass.simpleName).take(512))
        }
        token.applicationBatchCompleted(user, row)
        row
    }
    val result = ApplicationActionResults.finish(user, items)
    return if(items.all { it["status"] == "NO_OP" }) result + ("status" to "NO_OP") else result
}

/** Fresh per-evaluation snapshots; each adapter is prepared once for the binding's actual loader. */
internal class ApplicationServiceStateControls(private val access: SystemControlAccess, private val user: Int) : SystemControlBinding {
    private val owned = ArrayList<SystemControlAccess.Service>()
    private fun own(service: SystemControlAccess.Service) = service.also { owned += it }
    private val am by lazy { own(access.service("activity", "android.app.IActivityManager")) }
    private val localAm by lazy { am.api.also { check(access.type("com.android.server.am.ActivityManagerService").isInstance(it)) { "服务快照需要本地 AMS" } } }
    private val target by lazy { HukoriCallTarget(am.api, am.type) }
    private val services by lazy { target.required("getServices", List::class.java, Integer.TYPE, Integer.TYPE) }
    private val processes by lazy { target.required("getRunningAppProcesses", List::class.java) }
    private val memory by lazy { target.required("getMemoryInfo", Void.TYPE, ActivityManager.MemoryInfo::class.java) }
    private val windows by lazy { ApplicationWindowSnapshot(access, own(access.service("window", "android.view.IWindowManager"))) }
    private val tasks by lazy { ApplicationTaskAccess(access, am, ::own) }
    private val activities by lazy { ApplicationActivityAccess(access, tasks.service) }
    override val valid get() = owned.all { it.valid }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any = error("不是动作")
    override fun sampleKey(plan: SystemControlPlan): Any = plan.provider
    override fun read(plan: SystemControlPlan, token: RunToken): Any {
        token.check()
        return when(plan.provider) {
            ApplicationServices.MEMORY -> ActivityManager.MemoryInfo().also { memory.invokeWithArguments(it) }.availMem
            ApplicationServices.SERVICE_RUNNING -> {
                val serviceCall = services; val processCall = processes
                // Both AMS calls are reentrant on the same service monitor; no mutable record escapes.
                synchronized(localAm) {
                    val rows = serviceCall.invokeWithArguments(4096, 0) as? List<*> ?: throw CapabilityUnavailable("服务列表读取失败")
                    val procs = processCall.invokeWithArguments() as? List<*> ?: throw CapabilityUnavailable("进程列表读取失败")
                    if(rows.size >= 4096 || procs.size >= 4096) throw CapabilityUnavailable("服务或进程数量超过快照预算")
                    ApplicationServiceRuntime.Services(rows.map {
                        val row = it as? ActivityManager.RunningServiceInfo ?: throw CapabilityUnavailable("服务记录类型不匹配")
                        val name = row.service ?: throw CapabilityUnavailable("服务组件身份缺失")
                        ApplicationServiceRuntime.Service(ApplicationComponent(name.packageName, name.className), row.uid, row.pid, row.restarting != 0L)
                    }, procs.map {
                        val row = it as? ActivityManager.RunningAppProcessInfo ?: throw CapabilityUnavailable("进程记录类型不匹配")
                        ApplicationServiceRuntime.Process(row.processName, row.uid, row.pid)
                    })
                }
            }
            ApplicationServices.WINDOW_FOCUS -> windows.read()
            ApplicationServices.ACTIVITY_VISIBLE -> {
                val source = activities
                windows.withDisplay { display -> ApplicationServiceRuntime.Activities(display, source.snapshot().map {
                    ApplicationServiceRuntime.Activity(ApplicationComponent(it.packageName, it.className), it.user, it.display, it.visible)
                }) }
            }
            else -> error("未知应用状态条件")
        }
    }
    override fun matches(plan: SystemControlPlan, value: Any) = ApplicationServiceRuntime.matches(plan, user, value)
    override fun close() {
        var failure: Throwable? = null
        owned.toList().asReversed().forEach { try { it.close(); owned.remove(it) } catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) } }
        failure?.let { throw it }
    }
}

internal class ApplicationWindowSnapshot(access: SystemControlAccess, service: SystemControlAccess.Service) {
    private val wm = access.type("com.android.server.wm.WindowManagerService")
    private val receiver = service.api.also { check(wm.isInstance(it)) { "窗口快照需要本地 WMS" } }
    private val lock = ApplicationMembers.field(wm, "mGlobalLock") { it == access.type("com.android.server.wm.WindowManagerGlobalLock") }.get(receiver)
    private val rootType = access.type("com.android.server.wm.RootWindowContainer")
    private val root = ApplicationMembers.field(wm, "mRoot") { it == rootType }
    private val displayType = access.type("com.android.server.wm.DisplayContent")
    private val top = ApplicationMembers.method(rootType, "getTopFocusedDisplayContent", displayType)
    private val displayId = ApplicationMembers.field(displayType, "mDisplayId") { it == Integer.TYPE }
    private val windowType = access.type("com.android.server.wm.WindowState")
    private val focus = ApplicationMembers.field(displayType, "mCurrentFocus") { it == windowType }
    private val pkg = ApplicationMembers.method(windowType, "getOwningPackage", String::class.java)
    private val uid = ApplicationMembers.method(windowType, "getOwningUid", Integer.TYPE)
    private fun display() = ApplicationMembers.call(top, requireNotNull(root.get(receiver))) ?: throw CapabilityUnavailable("当前显示屏未就绪")
    fun <T> withDisplay(block: (Int) -> T): T = synchronized(lock) { block(displayId.getInt(display())) }
    fun read(): ApplicationServiceRuntime.Window = synchronized(lock) {
        val display = display(); val id = displayId.getInt(display)
        val window = focus.get(display) ?: return@synchronized ApplicationServiceRuntime.Window(null, null, id)
        val owner = ApplicationMembers.call(uid, window) as Int
        if(owner < 0) throw CapabilityUnavailable("窗口用户身份未知")
        val name = ApplicationMembers.call(pkg, window) as? String ?: throw CapabilityUnavailable("窗口应用身份未知")
        ApplicationServiceRuntime.Window(owner / 100000, name, id)
    }
}
