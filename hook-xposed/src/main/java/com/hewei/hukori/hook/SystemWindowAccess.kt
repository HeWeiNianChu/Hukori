package com.hewei.hukori.hook

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.UserHandle
import android.view.WindowManager
import com.hewei.hukori.ipc.HukoriWindowFactory
import com.hewei.hukori.ipc.HukoriWindowLease
import com.hewei.hukori.ipc.HukoriWindowCapture
import com.hewei.hukori.model.*
import java.lang.reflect.Method

/** Prepared ordinary platform calls. No Hook, scan, device-control profile or framework mutation. */
internal class SystemWindowAccess(private val system: Context, private val module: Context, private val loader: ClassLoader, private val ui: Handler) : HukoriWindowFactory, AutoCloseable {
    private val displays = system.getSystemService(DisplayManager::class.java)
    private fun type(name: String) = Class.forName(name, false, loader)
    private fun field(owner: Any, name: String): Any {
        var cls: Class<*>? = owner.javaClass
        while (cls != null) {
            try { return requireNotNull(cls.getDeclaredField(name).apply { isAccessible = true }.get(owner)) }
            catch (_: NoSuchFieldException) { cls = cls.superclass }
        }
        error("缺少窗口平台字段：$name")
    }
    private val policy by lazy {
        val service = type("com.android.server.LocalServices").getMethod("getService", Class::class.java)
            .invoke(null, type("com.android.server.wm.WindowManagerInternal")) ?: error("窗口服务尚未就绪")
        field(field(service, "this\$0"), "mPolicy")
    }
    private val layerMethod: Method by lazy {
        val cls = runCatching { type("com.android.server.policy.WindowManagerPolicy") }
            .getOrElse { type("android.view.WindowManagerPolicy") }
        runCatching { cls.getMethod("getWindowLayerFromTypeLw", Integer.TYPE, java.lang.Boolean.TYPE, java.lang.Boolean.TYPE) }
            .getOrElse { cls.getMethod("getWindowLayerFromTypeLw", Integer.TYPE, java.lang.Boolean.TYPE) }
    }
    private val roundedFlag by lazy { runCatching { WindowManager.LayoutParams::class.java.getField("PRIVATE_FLAG_IS_ROUNDED_CORNERS_OVERLAY").getInt(null) }.getOrNull() }
    private val surface get() = HukoriWindowCapture.dialogSurfaceAvailable
    private val names by lazy {
        WindowManager.LayoutParams::class.java.fields.filter { it.name.startsWith("TYPE_") && it.type == Integer.TYPE && it.name != "TYPE_CHANGED" }
            .map { it.getInt(null) to it.name }.filter { it.first in 1..2999 }.distinctBy { it.first }
    }
    private val levels = HashMap<Pair<Boolean, Boolean>, List<DialogWindowLevel>>()
    override fun state(query: RuntimeWindowQuery, applicationAllowed: Boolean): RuntimeWindowState {
        val identity = android.os.Binder.clearCallingIdentity()
        try { return runCatching {
        require(query.displayId >= 0)
        check(query.purpose != RuntimeWindowPurpose.DIALOG || query.displayId == 0) { "对话框当前使用主显示屏" }
        if (query.purpose in setOf(RuntimeWindowPurpose.SCREENSHOT_SELECTION, RuntimeWindowPurpose.SCREENSHOT_FEEDBACK))
            HukoriWindowCapture.requireScreenshotWindow(query.displayId, query.application)
        check(displays.getDisplay(query.displayId) != null) { "目标显示屏不存在" }
        val rounded = query.capture == DialogCapture.ROUNDED_OVERLAY
        val rows = synchronized(levels) { levels[query.application to rounded] } ?: run {
            val method = layerMethod
            val target = policy
            val result = names.map { (number, name) ->
                var reason = RuntimeWindows.unavailable(number, query.application)
                if (rounded && (query.application || roundedFlag == null || method.parameterCount != 3)) reason = "当前宿主没有已核对的圆角覆盖层策略"
                val layer = runCatching {
                    if (method.parameterCount == 3) method.invoke(target, number, !query.application, rounded) as Int
                    else method.invoke(target, number, !query.application) as Int
                }.getOrDefault(-1)
                if (layer < 0 && reason.isEmpty()) reason = "无法读取此窗口类型的策略层级"
                DialogWindowLevel(number, name, layer, reason.isEmpty(), reason)
            }.sortedWith(compareBy<DialogWindowLevel> { it.layer }.thenBy { it.type })
            synchronized(levels) { levels[query.application to rounded] = result }; result
        }
        val scoped = rows.map { row ->
            val restriction = RuntimeWindows.unavailable(row.type, query)
            when {
                restriction.isNotEmpty() -> row.copy(available = false, reason = restriction)
                query.application && !applicationAllowed -> row.copy(available = false, reason = "应用框选宿主未就绪或未获得悬浮窗权限")
                query.capture == DialogCapture.SURFACE && !surface -> row.copy(available = false, reason = "当前平台缺少已核对的 Surface 截图隐藏接口")
                else -> row
            }
        }
        RuntimeWindowState(host = if (query.application) "application" else "system_server", displayId = query.displayId,
            levels = scoped, surfaceCaptureAvailable = !query.application && surface, query = query,
            // Only our dialog receives the rounded-overlay flag, never the IME itself.
            imeLayer = runCatching {
                if (layerMethod.parameterCount == 3) layerMethod.invoke(policy, 2011, true, false) as Int
                else layerMethod.invoke(policy, 2011, true) as Int
            }.getOrNull()?.takeIf { it >= 0 })
    }.getOrElse { RuntimeWindowState(host = if(query.application) "application" else "system_server", displayId = query.displayId, query = query, error = it.cause?.message ?: it.message.orEmpty()) }
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    private data class Key(val user: Int, val display: Int, val type: Int)
    private class Entry(val context: Context, val resources: Context, val release: (() -> Unit)?) {
        var users = 0
        var invalid = false
    }
    private fun ownerThread() = check(Looper.myLooper() === ui.looper) { "Window contexts belong to the window Looper" }
    // WindowContext (and older display Context) receives platform configuration changes. Rebuild
    // only the module resource overlay when that actual configuration changes; never mutate a
    // process/shared Resources object or pin a rotation/density snapshot for the cached window.
    private fun resourcesFor(host: Context): Context = object : ContextWrapper(module) {
        private var configuration: Configuration? = null
        private var current: Context? = null
        @Synchronized private fun scoped(): Context {
            val next = host.resources.configuration
            if (configuration != next) {
                val copy = Configuration(next)
                current = module.createConfigurationContext(copy)
                configuration = copy
            }
            return requireNotNull(current)
        }
        override fun getResources() = scoped().resources
        override fun getAssets() = scoped().assets
        override fun getTheme() = scoped().theme
    }
    // Only the window thread acquires/releases contexts. Live entries cannot be evicted.
    private val contexts = LinkedHashMap<Key, Entry>(16, .75f, true)
    private var closed = false
    private var listening = false
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {} // Window/display contexts update their configuration.
        override fun onDisplayRemoved(displayId: Int) {
            contexts.filterKeys { it.display == displayId }.values.forEach { it.invalid = true }
            runCatching { trim() }.onFailure { android.util.Log.e("HukoriWindows", "Removed display context remains owned", it) }
        }
    }
    private val activityThread by lazy {
        val cls = Class.forName("android.app.ActivityThread")
        cls.getMethod("currentActivityThread").invoke(null) ?: error("系统 UI 上下文尚未就绪")
    }
    private val uiContext by lazy { activityThread.javaClass.getMethod("getSystemUiContext") }
    private val displayContext by lazy {
        listOf("getSystemUiContext", "createSystemUiContext").firstNotNullOfOrNull { name ->
            runCatching { activityThread.javaClass.getMethod(name, Integer.TYPE) }.getOrNull()
        }
    }
    private val asUser by lazy { Context::class.java.getMethod("createContextAsUser", UserHandle::class.java, Integer.TYPE) }
    private val releaseWindow by lazy {
        if (Build.VERSION.SDK_INT >= 30) runCatching { Class.forName("android.window.WindowContext").getMethod("release") }.getOrNull() else null
    }
    override fun acquire(userId: Int, displayId: Int, type: Int): HukoriWindowLease {
        ownerThread(); check(!closed)
        val key = Key(userId, displayId, type)
        val entry = contexts[key] ?: run {
            trim()
            check(contexts.size < 80) { "窗口上下文尚未释放，已达到缓存预算" }
            if (!listening) { displays.registerDisplayListener(displayListener, ui); listening = true }
            val display = displays.getDisplay(displayId) ?: error("目标显示屏不存在")
            val ui = (displayContext?.invoke(activityThread, displayId) ?: uiContext.invoke(activityThread)) as Context
            val user = asUser.invoke(ui, UserHandle.getUserHandleForUid(userId * 100000), 0) as Context
            val visual = user.createDisplayContext(display)
            val release = releaseWindow
            val host = if (Build.VERSION.SDK_INT >= 30 && release != null) visual.createWindowContext(type, null) else visual
            try {
                Entry(host, resourcesFor(host),
                    if (host !== visual) ({ release!!.invoke(host); Unit }) else null).also { contexts[key] = it }
            } catch (t: Throwable) { if (host !== visual) runCatching { release!!.invoke(host) }.onFailure(t::addSuppressed); throw t }
        }
        check(!entry.invalid) { "旧显示屏或用户的窗口尚未退出" }
        entry.users++
        return object : HukoriWindowLease {
            private var released = false
            override val context get() = entry.context
            override val resources get() = entry.resources
            override fun close() {
                ownerThread()
                if (released) return
                check(entry.users > 0)
                entry.users--; released = true
                trim()
            }
        }
    }
    private fun trim() {
        val idle = contexts.entries.filter { it.value.users == 0 }
        val invalid = idle.filter { it.value.invalid }
        val valid = idle.filterNot { it.value.invalid }
        releaseEntries(invalid + valid.take((valid.size - 8).coerceAtLeast(0)))
    }
    private fun releaseEntries(entries: List<Map.Entry<Key, Entry>>) {
        var failure: Throwable? = null
        entries.forEach { (key, entry) ->
            try { entry.release?.invoke(); contexts.remove(key) }
            catch (t: Throwable) { if (failure == null) failure = t else if (failure !== t) failure!!.addSuppressed(t) }
        }
        failure?.let { throw it }
    }
    fun invalidateUser(currentUser: Int) {
        ownerThread()
        contexts.filterKeys { it.user != currentUser }.values.forEach { it.invalid = true }
        synchronized(levels) { levels.clear() }
        trim()
    }
    fun clearIdle() {
        ownerThread()
        releaseEntries(contexts.entries.filter { it.value.users == 0 }.toList())
    }
    override fun close() {
        ownerThread(); closed = true
        clearIdle()
        check(contexts.isEmpty()) { "窗口上下文仍被使用" }
        if (listening) { displays.unregisterDisplayListener(displayListener); listening = false }
        synchronized(levels) { levels.clear() }
    }
}
