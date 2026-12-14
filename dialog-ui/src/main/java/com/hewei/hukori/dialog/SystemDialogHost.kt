package com.hewei.hukori.dialog

import android.content.*
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.*
import android.view.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.ComposeView
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.DialogDeadline
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Local system-server renderer. IPC authentication stays at the manager/engine boundary. */
class SystemDialogHost(private val context: Context, private val ui: Handler,
    private val factory: HukoriWindowFactory, private val currentUser: () -> Int,
    private val composeStarting: () -> Unit, private val surfaceIo: java.util.concurrent.Executor) : AutoCloseable {
    private val picker = InputPickerHost(ui, factory, composeStarting, ::notifyIdle)
    @Volatile private var lastAppearance: AppearancePreferences = AppearancePreferences()
    fun pick(id: String, request: InputPickRequest, session: HukoriPickerSession, appearance: AppearancePreferences = lastAppearance) =
        picker.show(id, request, session, appearance)
    fun dismissPick(id: String) = picker.dismiss(id)
    private val pending = ConcurrentHashMap<String, AtomicBoolean>()
    private val windows = HashMap<String, OwnedWindow>()
    private val closed = AtomicBoolean()
    private val closedSignal = java.util.concurrent.CompletableFuture<Unit>()
    private var generation = Long.MIN_VALUE
    fun show(request: DialogRequest, cleanupFailed: (Throwable) -> Unit = {}, callback: (DialogReply) -> Unit): AutoCloseable {
        lastAppearance = request.appearance
        val cancelled = AtomicBoolean()
        synchronized(pending) {
            check(!closed.get()); require(pending.size < 32)
            check(pending.putIfAbsent(request.id, cancelled) == null)
        }
        check(ui.post {
            if (closed.get() || cancelled.get()) {
                pending.remove(request.id); deliver(callback, DialogReply("cancelled", error = "请求已取消")); return@post
            }
            try {
                check(request.generation >= generation) { "过期的模块请求" }
                check(request.userId == currentUser()) { "用户已切换" }
                generation = request.generation
                check(windows.isEmpty()) { "上一对话框尚未完整退出" }
                val window = OwnedWindow(request, callback, cleanupFailed)
                windows[request.id] = window; window.show()
            } catch (t: Throwable) {
                val owned = windows[request.id]
                if (owned != null) owned.finish(DialogReply("cancelled", error = t.message ?: "无法创建窗口"))
                else { pending.remove(request.id); deliver(callback, DialogReply("cancelled", error = t.message ?: "无法创建窗口")) }
            }
        }) { pending.remove(request.id); "窗口线程已退出" }
        return AutoCloseable { cancelled.set(true); dismiss(request.id) }
    }
    fun dismiss(id: String) {
        pending[id]?.set(true)
        check(ui.post { windows[id]?.finish(DialogReply("cancelled", error = "请求已取消")) }) { "窗口线程已退出，资源尚未移除" }
    }
    private fun windowsIdle() = pending.isEmpty() && picker.isIdle()
    fun isIdle() = windowsIdle() && !HukoriSurfaceCommit.hasUnreleased
    private fun deliver(callback: (DialogReply) -> Unit, reply: DialogReply) {
        try { callback(reply) } catch (t: Throwable) { android.util.Log.e("HukoriDialog", "Result callback failed", t) }
        finally { notifyIdle() }
    }
    private fun notifyIdle() { if (closed.get() && windowsIdle()) closedSignal.complete(Unit) }
    fun whenClosed(complete: () -> Unit) { closedSignal.thenRun { HukoriSurfaceCommit.whenReleased(complete) } }
    private inner class OwnedWindow(val request: DialogRequest, val callback: (DialogReply) -> Unit, val cleanupFailed: (Throwable) -> Unit) {
        val spec = request.spec
        private var result: DialogReply? = null
        private var delivered = false
        private var shown = 0L
        private var lease: HukoriWindowLease? = null
        private var dialog: HukoriComposeDialog? = null
        private var compose: ComposeView? = null
        private var composition: HukoriComposition? = null
        private var active by mutableStateOf(true)
        private var surfaceReady = false
        private var directSurface = false
        private var surfaceCommits = 0
        private var surfaceEpoch = 0L
        private var failureReported = false
        private var surfaceRoot: Any? = null
        private var surfaceCallback: Any? = null
        private var receiver = false
        private val deadline = DialogDeadline(spec.timeoutMode, spec.timeoutMs)
        private val clock: () -> Long = { SystemClock.elapsedRealtime() }
        private val timeout = Runnable { if (!expired()) schedule() }
        private val screen = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { if (!expired()) schedule() } }
        fun show() {
            val acquired = factory.acquire(request.userId, 0, spec.style.windowType); lease = acquired
            val host = object : ContextWrapper(acquired.context) {
                override fun getResources() = acquired.resources.resources
                override fun getAssets() = acquired.resources.assets
                override fun getClassLoader() = SystemDialogHost::class.java.classLoader!!
            }
            composeStarting()
            val ownedDialog = HukoriComposeDialog(host, ui, { finish(DialogReply("back")) }, ::activity,
                { finish(DialogReply("cancelled", error = "界面交互失败：${it.message}")) }); dialog = ownedDialog
            ownedDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
            val window = requireNotNull(ownedDialog.window)
            window.setType(spec.style.windowType)
            window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN)
            if (Build.VERSION.SDK_INT >= 28) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false)
            }
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            if (spec.style.capture == DialogCapture.SURFACE) {
                val params = window.attributes
                directSurface = HukoriWindowCapture.prepareDialog(host, params)
                window.attributes = params
            }
            if (spec.style.capture == DialogCapture.ROUNDED_OVERLAY) {
                val params = window.attributes
                val flag = WindowManager.LayoutParams::class.java.getField("PRIVATE_FLAG_IS_ROUNDED_CORNERS_OVERLAY").getInt(null)
                val field = WindowManager.LayoutParams::class.java.getField("privateFlags")
                field.setInt(params, field.getInt(params) or flag); window.attributes = params
            }
            ownedDialog.setCancelable(true); ownedDialog.setCanceledOnTouchOutside(false)
            ownedDialog.setOnDismissListener { if (result == null) finish(DialogReply("back")) }
            val rendering = HukoriComposition(ownedDialog.context, ui,
                { finish(DialogReply("cancelled", error = "界面渲染失败：${it.message}")) }, ::retireIfReady)
            composition = rendering
            val view = rendering.view; compose = view
            // This active flag also disables focus/IME callbacks while the owner is retiring.
            rendering.content {
                val backProgress by ownedDialog.backProgress
                CompositionLocalProvider(com.hewei.hukori.ui.design.LocalHukoriContentActive provides active) {
                    DialogContent(spec, request.appearance, ::activity, { if (result == null) finish(it) }, active = { result == null }, backProgress = backProgress)
                }
            }
            val frame = object : android.widget.FrameLayout(ownedDialog.context) {
                private fun failed(t: Throwable) { ui.post { finish(DialogReply("cancelled", error = "界面布局或绘制失败：${t.message}")) } }
                override fun onMeasure(w: Int, h: Int) { try { super.onMeasure(w, h) } catch (t: Throwable) { setMeasuredDimension(0, 0); failed(t) } }
                override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) { try { super.onLayout(changed, l, t, r, b) } catch (e: Throwable) { failed(e) } }
                override fun dispatchDraw(canvas: android.graphics.Canvas) { if (result == null) try { super.dispatchDraw(canvas) } catch (e: Throwable) { failed(e) } }
            }
            frame.addView(view, android.widget.FrameLayout.LayoutParams(-1, -1)); ownedDialog.setContentView(frame)
            view.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    if (result != null || expired()) return false
                    if (directSurface) try {
                        if (surfaceRoot == null) installSurfaceListener(view)
                        if (!surfaceReady) {
                            if (surfaceCommits == 0) hideSurface()
                            return false
                        }
                    } catch (t: Throwable) { finish(DialogReply("cancelled", error = "截图隐藏失败：${t.message}")); return false }
                    if (shown == 0L) { shown = SystemClock.elapsedRealtimeNanos(); deadline.show(clock()); schedule() }
                    return true
                }
            })
            ownedDialog.show(); window.setLayout(-1, -1)
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_ON), null, ui, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("DEPRECATION") context.registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_ON), null, ui)
            receiver = true
        }
        private fun installSurfaceListener(view: View) {
            val root = View::class.java.getDeclaredMethod("getViewRootImpl").apply { isAccessible = true }.invoke(view) ?: error("窗口尚无 Surface")
            val callbackClass = Class.forName("android.view.ViewRootImpl\$SurfaceChangedCallback")
            val listener = Proxy.newProxyInstance(callbackClass.classLoader, arrayOf(callbackClass)) { proxy, method, args ->
                when (method.name) {
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "toString" -> "HukoriDialogSurface"
                    "surfaceCreated", "surfaceReplaced" -> {
                        surfaceEpoch++; surfaceReady = false
                        if (result == null) runCatching {
                            // ViewRootImpl owns this transaction. Add our flag without apply/close.
                            hideSurface(args?.firstOrNull { it != null && HukoriSurfaceCommit.isTransaction(it) })
                        }.onFailure { ui.post { finish(DialogReply("cancelled", error = "Surface 重建后无法隐藏截图")) } }
                        null
                    }
                    "surfaceDestroyed" -> { surfaceEpoch++; surfaceReady = false; null }
                    else -> null
                }
            }
            surfaceRoot = root; surfaceCallback = listener
            root.javaClass.getMethod("addSurfaceChangedCallback", callbackClass).invoke(root, listener)
        }
        private fun hideSurface(shared: Any? = null) {
            check(surfaceRoot != null) { "窗口 Surface 不可用" }
            val surface = HukoriWindowCapture.surface(requireNotNull(compose))
            val transaction = shared ?: HukoriSurfaceCommit.create()
            try { HukoriWindowCapture.skipScreenshot(transaction, surface) }
            catch (t: Throwable) {
                if (shared == null) runCatching { HukoriSurfaceCommit.close(transaction) }.onFailure(t::addSuppressed)
                throw t
            }
            if (shared != null) { surfaceReady = true; return }
            surfaceCommits++
            val epoch = surfaceEpoch
            HukoriSurfaceCommit.apply(transaction, surfaceIo, ui) { outcome ->
                surfaceCommits--
                if (result != null) retireIfReady()
                else if (outcome.isFailure) finish(DialogReply("cancelled", error = "截图隐藏提交失败：${outcome.exceptionOrNull()?.message}"))
                else if (epoch == surfaceEpoch) { surfaceReady = true; compose?.postInvalidateOnAnimation() }
            }
        }
        private fun activity() { if (result == null && !expired()) deadline.activity(clock()) }
        private fun expired(): Boolean {
            if (result != null) return true
            if (deadline.remaining(clock()) == 0L) { finish(DialogReply("timeout")); return true }; return false
        }
        private fun schedule() { ui.removeCallbacks(timeout); deadline.remaining(clock())?.let { ui.postDelayed(timeout, it.coerceAtLeast(1)) } }
        fun finish(value: DialogReply) {
            if (result == null) result = value.copy(shownNanos = shown, finishedNanos = SystemClock.elapsedRealtimeNanos())
            active = false
            val cleanup = runCatching { dispose() }.exceptionOrNull()
            if (cleanup != null) {
                android.util.Log.e("HukoriDialog", "Window cleanup failed; ownership retained", cleanup)
                if (!failureReported) { failureReported = true; runCatching { cleanupFailed(cleanup) } }
            }
            retireIfReady()
        }
        private fun retireIfReady() {
            if (result == null || delivered || dialog != null || compose != null || receiver || surfaceRoot != null || surfaceCommits != 0) return
            val rendering = composition
            if (rendering != null && !rendering.isRetired) return
            composition = null
            try { lease?.close(); lease = null }
            catch (t: Throwable) {
                if (!failureReported) { failureReported = true; runCatching { cleanupFailed(t) } }
                return
            }
            windows.remove(request.id); pending.remove(request.id); delivered = true
            deliver(callback, requireNotNull(result))
        }
        private fun dispose() {
            ui.removeCallbacks(timeout)
            var failure: Throwable? = null
            fun release(block: () -> Unit) { try { block() } catch (t: Throwable) { if (failure == null) failure = t else if (failure !== t) failure!!.addSuppressed(t) } }
            release { if (receiver) { context.unregisterReceiver(screen); receiver = false } }
            release {
                val root = surfaceRoot; val listener = surfaceCallback
                if (root != null && listener != null) root.javaClass.getMethod("removeSurfaceChangedCallback", Class.forName("android.view.ViewRootImpl\$SurfaceChangedCallback")).invoke(root, listener)
                surfaceRoot = null; surfaceCallback = null
            }
            release { dialog?.stopInteraction(); dialog?.removeWindow(); dialog = null }
            release { composition?.close(); compose = null }
            failure?.let { throw it }
        }
    }
    override fun close() {
        synchronized(pending) { closed.set(true); pending.values.forEach { it.set(true) } }
        picker.close()
        check(ui.post {
            runCatching { HukoriSurfaceCommit.retryFailedCloses() }
                .onFailure { android.util.Log.e("HukoriDialog", "Surface cleanup failed; owner retained", it) }
            windows.values.toList().forEach { it.finish(DialogReply("cancelled", error = "宿主已退出")) }
            notifyIdle()
        }) { "窗口线程未能清理" }
    }
}
