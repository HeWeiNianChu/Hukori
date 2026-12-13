package com.hewei.hukori.data

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.*
import android.provider.Settings
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.screentools.HukoriScreenToolHost
import com.hewei.hukori.screentools.HukoriToolWorkerBinding
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.util.concurrent.*

/** Ordinary app UID/window identity, isolated from both the editor and native model worker. */
class ScreenToolHostService : Service() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var io: ThreadPoolExecutor
    private lateinit var host: HukoriScreenToolHost
    @Volatile private var closing = false
    private fun report(error: Throwable) { android.util.Log.e("HukoriToolHost", "Application window host", error) }

    override fun onCreate() {
        super.onCreate()
        try {
            check(Process.myUid() == applicationInfo.uid && Process.myUid() % 100000 >= 10000)
            retained.toList().forEach { it.closeOwned() }
            check(retained.isEmpty()) { "上一应用窗口宿主尚未退出" }
            // Only capture and this session's window identity members are opened. No
            // process-wide exemption for View/WindowManager or another runtime.
            if (Build.VERSION.SDK_INT >= 28) HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/view/WindowManager\$LayoutParams;->accessibilityTitle",
                "Landroid/view/View;->getViewRootImpl",
                "Landroid/view/ViewRootImpl;->getSurfaceControl",
                "Landroid/view/SurfaceControl;->isValid",
                "Landroid/view/SurfaceControl\$Transaction;-><init>",
                "Landroid/view/SurfaceControl\$Transaction;->hide",
                "Landroid/view/SurfaceControl\$Transaction;->show",
                "Landroid/view/SurfaceControl\$Transaction;->close",
                "Landroid/view/SurfaceControl\$Transaction;->apply",
                "Landroid/view/SurfaceControl\$Transaction;->addTransactionCommittedListener",
            )
            io = object : ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, ArrayBlockingQueue(64),
                ThreadFactory { task -> Thread(task, "hukori-tool-host-io").apply {
                    isDaemon = true
                    uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> report(error) }
                } }) {
                override fun terminated() { retained.remove(this@ScreenToolHostService) }
            }.apply { allowCoreThreadTimeOut(true) }
            val factory = object : HukoriWindowFactory {
                override fun state(query: RuntimeWindowQuery, applicationAllowed: Boolean): RuntimeWindowState {
                    val permission = Settings.canDrawOverlays(this@ScreenToolHostService)
                    val available = !closing && query.application && query.purpose in setOf(RuntimeWindowPurpose.SCREEN_COPY, RuntimeWindowPurpose.SCREEN_DRAWBOARD) &&
                        getSystemService(DisplayManager::class.java).getDisplay(query.displayId) != null && permission
                    return RuntimeWindowState(query = query, host = "application", displayId = query.displayId,
                        levels = listOf(DialogWindowLevel(2038, "TYPE_APPLICATION_OVERLAY", -1, available,
                            if (!permission) "请授予应弦悬浮窗权限" else if (!available) "应用窗口宿主或显示屏不可用" else "")))
                }
                override fun acquire(userId: Int, displayId: Int, type: Int): HukoriWindowLease {
                    check(Looper.myLooper() === ui.looper && !closing)
                    require(userId == Process.myUid() / 100000 && type == 2038)
                    check(Settings.canDrawOverlays(this@ScreenToolHostService)) { "请授予应弦悬浮窗权限" }
                    val display = requireNotNull(getSystemService(DisplayManager::class.java).getDisplay(displayId)) { "显示屏不存在" }
                    val visual = createDisplayContext(display)
                    // Resolve the disposal contract before creating an owned WindowContext.
                    val release = if (Build.VERSION.SDK_INT >= 30) HiddenApiBypass.getDeclaredMethod(
                        Class.forName("android.window.WindowContext"), "release").apply { isAccessible = true } else null
                    val visualContext = if (Build.VERSION.SDK_INT >= 30) visual.createWindowContext(type, null) else visual
                    return object : HukoriWindowLease {
                        private var closed = false
                        override val context: Context = visualContext
                        override val resources: Context = visualContext
                        override fun close() {
                            check(Looper.myLooper() === ui.looper)
                            if (!closed) { release?.invoke(visualContext); closed = true }
                        }
                    }
                }
            }
            host = HukoriScreenToolHost(ui, io, factory, { Process.myUid() / 100000 }, { request ->
                require(request.spec.host == ScreenToolHost.APPLICATION && request.userId == Process.myUid() / 100000)
                val component = ComponentName(packageName, "com.hewei.hukori.screentools.worker.HukoriScreenToolWorkerService")
                HukoriToolWorkerBinding(Process.myUid(), component,
                    { connection -> bindService(Intent().setComponent(component), connection, Context.BIND_AUTO_CREATE) },
                    ::unbindService)
            }, { DialogCaller.enforceUid(Process.SYSTEM_UID) }, ::report, ::finishClose, {
                (applicationContext as? com.hewei.hukori.HukoriApplication)?.repository?.appearance?.value ?: AppearancePreferences()
            })
        } catch (error: Throwable) { report(error); closeOwned() }
    }
    override fun onBind(intent: Intent): IBinder? = if (::host.isInitialized && !closing) host else null
    override fun onUnbind(intent: Intent): Boolean { closeOwned(); return false }
    override fun onDestroy() { closeOwned(); super.onDestroy() }
    private fun closeOwned() {
        closing = true; retained.add(this)
        try { if (::host.isInitialized) host.close() } catch (error: Throwable) { report(error) }
        finishClose()
    }
    private fun finishClose() {
        if (!closing || ::host.isInitialized && !host.isRetired) return
        if (::io.isInitialized) io.shutdown() else retained.remove(this)
    }
    companion object { private val retained = ConcurrentHashMap.newKeySet<ScreenToolHostService>() }
}
