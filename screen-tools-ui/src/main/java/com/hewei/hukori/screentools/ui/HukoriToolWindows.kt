package com.hewei.hukori.screentools.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.*
import android.widget.FrameLayout
import androidx.appcompat.view.ContextThemeWrapper
import com.hewei.hukori.ipc.HukoriSurfaceCommit
import com.hewei.hukori.ipc.HukoriWindowCapture
import com.hewei.hukori.ipc.HukoriWindowLease
import com.hewei.hukori.model.AppearancePreferences
import com.hewei.hukori.screentools.R
import com.hewei.hukori.screentools.lifecycle.HukoriCleanup
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/** Identity and WindowManager belong to the lease; only rendering resources belong to the APK. */
class HukoriToolWindows(
    private val lease: HukoriWindowLease,
    val type: Int,
    private val sessionId: String,
    private val ui: Handler,
    private val surfaceIo: Executor,
    private val failed: (Throwable) -> Unit,
    private val changed: () -> Unit,
    private val appearance: AppearancePreferences = AppearancePreferences(),
) : AutoCloseable {
    private var lastBaseConfig: Configuration? = null
    private var themedResources: Context? = null
    private fun resolvedResourcesContext(): Context {
        val nightOverride = when (appearance.themeMode) {
            "LIGHT", "MONET_LIGHT" -> Configuration.UI_MODE_NIGHT_NO
            "DARK", "MONET_DARK" -> Configuration.UI_MODE_NIGHT_YES
            else -> null
        }
        val scale = appearance.scalePercent.coerceIn(80, 110) / 100f
        if (nightOverride == null && scale == 1f) return lease.resources
        val current = lease.resources.resources.configuration
        if (lastBaseConfig != current || themedResources == null) {
            val copy = Configuration(current).apply {
                if (nightOverride != null) {
                    uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightOverride
                }
                if (scale != 1f) {
                    fontScale = (if (fontScale > 0f) fontScale else 1f) * scale
                }
            }
            themedResources = lease.resources.createConfigurationContext(copy)
            lastBaseConfig = Configuration(current)
        }
        return requireNotNull(themedResources)
    }
    val context: Context = ContextThemeWrapper(object : ContextWrapper(lease.context), HukoriAppearanceContext {
        override val appearance: AppearancePreferences get() = this@HukoriToolWindows.appearance
        override fun getResources() = resolvedResourcesContext().resources
        override fun getAssets() = resolvedResourcesContext().assets
        override fun getClassLoader() = HukoriToolWindows::class.java.classLoader!!
        override fun getTheme() = resources.newTheme().apply { applyStyle(R.style.hukori_tools_Theme_GestureEVO, true) }
    }, R.style.hukori_tools_Theme_GestureEVO)
    val manager = requireNotNull(lease.context.getSystemService(WindowManager::class.java))
    private val entries = LinkedHashMap<View, FrameLayout>()
    private val pendingLayouts = LinkedHashMap<View, WindowManager.LayoutParams>()
    private val blurRequests = LinkedHashMap<View, Int>()
    private var closing = false
    private var leaseClosed = false
    private var excluding = false
    private var externalLaunch = false
    private var revision = 0L
    val isRetired: Boolean get() = closing && entries.isEmpty() && !excluding && !externalLaunch && leaseClosed
    val isEmpty: Boolean get() = entries.isEmpty()
    val canChangeWindows: Boolean get() = !closing && !excluding && !externalLaunch
    @Suppress("DEPRECATION")
    private fun metrics() = DisplayMetrics().also { manager.defaultDisplay.getRealMetrics(it) }
    val width: Int get() = metrics().widthPixels
    val height: Int get() = metrics().heightPixels
    val statusBarHeight: Int get() {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id == 0) 0 else context.resources.getDimensionPixelSize(id)
    }
    fun checkUi() = check(Looper.myLooper() === ui.looper) { "工具窗口必须在所属 UI 线程操作" }
    fun owns(view: View): Boolean { checkUi(); return view in entries }
    internal val callbackExecutor = Executor { task ->
        check(ui.post { try { task.run() } catch (error: Throwable) { failed(error) } }) { "工具 UI 线程已退出" }
    }

    /** Each visible panel owns its blur; closing one panel cannot clear another's request. */
    internal fun blurBehind(content: View, radius: Int) {
        checkUi(); require(radius in 0..72)
        if (radius == 0) blurRequests.remove(content)
        else {
            check(!closing && (content in blurRequests || blurRequests.size < 32))
            blurRequests[content] = radius
        }
        refreshBlur()
    }
    private fun blurRadius(window: View): Int = blurRequests.entries.maxOfOrNull { (content, radius) ->
        var current: View? = content
        while (current != null && current.visibility == View.VISIBLE) {
            if (current === window) return@maxOfOrNull radius
            current = current.parent as? View
        }
        0
    } ?: 0
    private fun decorateBlur(view: View, params: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT < 31) return
        val radius = blurRadius(view)
        params.blurBehindRadius = radius
        params.flags = if (radius > 0) params.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            else params.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
    }
    internal fun refreshBlur() {
        checkUi()
        if (closing || Build.VERSION.SDK_INT < 31) return
        entries.forEach { (view, root) ->
            val current = pendingLayouts[view] ?: root.layoutParams as WindowManager.LayoutParams
            val updated = WindowManager.LayoutParams().apply { copyFrom(current) }
            decorateBlur(view, updated)
            if (current.blurBehindRadius != updated.blurBehindRadius || current.flags != updated.flags) update(view, updated)
        }
    }

    fun configure(params: WindowManager.LayoutParams, flags: Int, width: Int, height: Int,
                  gravity: Int = Gravity.TOP or Gravity.LEFT, x: Int = 0, y: Int = 0,
                  allowDisplayCutout: Boolean = true, title: String) {
        checkUi()
        params.width = width; params.height = height; params.type = type
        params.flags = flags or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        params.format = PixelFormat.TRANSLUCENT
        params.gravity = gravity; params.x = x; params.y = y; params.title = title
        accessibilityTitle.set(params, com.hewei.hukori.model.ScreenToolWorkerProtocol.windowTitle(sessionId))
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        if (Build.VERSION.SDK_INT >= 28) params.layoutInDisplayCutoutMode =
            if (allowDisplayCutout) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
        if (Build.VERSION.SDK_INT >= 30) {
            params.setFitInsetsTypes(if (allowDisplayCutout) 0 else WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            if (allowDisplayCutout) params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        // Pure LIVE drawing remains usable without screenshot exclusion support. When
        // legacy metadata is available to this identity, install it before addView.
        if (!HukoriWindowCapture.directSurfaceAvailable &&
            lease.context.checkSelfPermission("android.permission.INTERNAL_SYSTEM_WINDOW") == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            HukoriWindowCapture.prepareScreenshotWindow(lease.context, params)
        }
    }

    fun add(view: View, params: WindowManager.LayoutParams, shown: (() -> Unit)? = null) {
        checkUi(); check(canChangeWindows && view !in entries && view.parent == null)
        check(entries.size < 24) { "屏幕工具窗口数量超过预算" }
        check(params.type == type) { "工具窗口类型与租约不一致" }
        val root = object : FrameLayout(context) {
            private var reported = false
            private fun report(error: Throwable) {
                if (reported) return
                reported = true
                if (!ui.post { failed(error) }) android.util.Log.e("HukoriScreenTools", "Window Looper stopped", error)
            }
            override fun onMeasure(w: Int, h: Int) { try { super.onMeasure(w, h) } catch (error: Throwable) { setMeasuredDimension(0,0); report(error) } }
            override fun onLayout(c: Boolean, l: Int, t: Int, r: Int, b: Int) { try { super.onLayout(c,l,t,r,b) } catch (error: Throwable) { report(error) } }
            override fun dispatchDraw(canvas: Canvas) { if (!closing) try { super.dispatchDraw(canvas) } catch (error: Throwable) { report(error) } }
            override fun dispatchTouchEvent(event: MotionEvent): Boolean = if (closing || excluding) true else try { super.dispatchTouchEvent(event) } catch (error: Throwable) { report(error); true }
            override fun dispatchKeyEvent(event: KeyEvent): Boolean = if (closing || excluding) true else try { super.dispatchKeyEvent(event) } catch (error: Throwable) { report(error); true }
        }
        root.clipChildren = false; root.clipToPadding = false
        root.addView(view, FrameLayout.LayoutParams(-1,-1))
        entries[view] = root
        if (shown != null) {
            var delivered = false
            fun deliver() {
                if (!delivered && !closing && entries[view] === root && root.isAttachedToWindow && root.width > 0 && root.height > 0) {
                    delivered = true
                    try { shown() } catch (error: Throwable) { failed(error) }
                }
            }
            val draw = object : ViewTreeObserver.OnDrawListener {
                override fun onDraw() {
                    root.post { if (root.viewTreeObserver.isAlive) root.viewTreeObserver.removeOnDrawListener(this) }
                    if (Build.VERSION.SDK_INT >= 29 && root.isHardwareAccelerated) root.viewTreeObserver.registerFrameCommitCallback { ui.post { deliver() } }
                    else root.post { deliver() }
                }
            }
            root.viewTreeObserver.addOnDrawListener(draw)
        }
        decorateBlur(view, params)
        try { manager.addView(root, params) }
        catch (error: Throwable) {
            // Retain partial attach ownership if removal also fails.
            if (root.parent == null && !root.isAttachedToWindow) {
                entries.remove(view); root.removeView(view)
            }
            throw error
        }
    }

    fun update(view: View, params: WindowManager.LayoutParams) {
        checkUi(); check(params.type == type)
        val root = entries[view] ?: error("窗口不属于此工具会话")
        if (closing) return
        decorateBlur(view, params)
        if (!canChangeWindows) pendingLayouts[view] = WindowManager.LayoutParams().apply { copyFrom(params) }
        else { manager.updateViewLayout(root, params); pendingLayouts.remove(view) }
    }
    fun remove(view: View) {
        checkUi()
        check(!excluding && !externalLaunch) { "窗口仍由截图或外部操作持有，等待真实退出后移除" }
        val root = entries[view] ?: return
        manager.removeViewImmediate(root)
        root.removeView(view)
        entries.remove(view)
        pendingLayouts.remove(view)
        changed()
    }
    fun displayChanged() { checkUi(); revision++ }

    /** Yield focus/touch to an explicitly launched app while keeping every window owner. */
    suspend fun <T> external(block: suspend () -> T): T {
        checkUi(); check(!closing && !excluding && !externalLaunch) { "工具窗口正在处理另一项操作" }
        externalLaunch = true
        val saved = entries.values.map { root ->
            Triple(root, WindowManager.LayoutParams().apply { copyFrom(root.layoutParams as WindowManager.LayoutParams) }, root.visibility)
        }
        try {
            saved.forEach { (root, original, _) ->
                val temporary = WindowManager.LayoutParams().apply {
                    copyFrom(original); flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                }
                manager.updateViewLayout(root, temporary)
                root.visibility = View.INVISIBLE
            }
            return block()
        } finally {
            val cleanup = HukoriCleanup()
            if (!closing) saved.forEach { (root, params, visibility) -> if (root in entries.values) cleanup.attempt {
                manager.updateViewLayout(root, params); root.visibility = visibility
            } }
            externalLaunch = false
            if (!closing) cleanup.attempt { applyPendingLayouts() }
            if (closing) cleanup.attempt { close() }
            changed(); cleanup.finish()
        }
    }

    /** A single explicit capture, excluding all owned tool/Pin surfaces at a real commit. */
    suspend fun <T> excluded(capture: suspend () -> T): T {
        checkUi(); check(!closing && !excluding && !externalLaunch)
        excluding = true
        val stamp = revision
        val roots = entries.values.toList()
        var surfaces: List<Any> = emptyList()
        try {
            surfaces = roots.filter { it.isAttachedToWindow && !HukoriWindowCapture.hasCreationExclusion(it) }
                .map(HukoriWindowCapture::surface)
            withContext(NonCancellable) { visibility(surfaces, false) }
            check(!closing && stamp == revision) { "屏幕工具会话或显示屏已变化" }
            return capture()
        } finally {
            try { if (!closing) withContext(NonCancellable) { visibility(surfaces, true) } }
            finally {
                excluding = false
                if (!closing) try { applyPendingLayouts() } catch (error: Throwable) { failed(error) }
                if (closing) try { close() } catch (error: Throwable) { failed(error) }
                changed()
            }
        }
    }
    private fun applyPendingLayouts() {
        val cleanup = HukoriCleanup()
        pendingLayouts.toList().forEach { (view, params) -> cleanup.attempt {
            entries[view]?.let { manager.updateViewLayout(it, params) }
            pendingLayouts.remove(view)
        } }
        cleanup.finish()
    }
    private suspend fun visibility(surfaces: List<Any>, visible: Boolean) {
        if (surfaces.isEmpty()) return
        val transaction = HukoriSurfaceCommit.create()
        try { surfaces.forEach { if (visible) HukoriSurfaceCommit.show(transaction,it) else HukoriSurfaceCommit.hide(transaction,it) } }
        catch (error: Throwable) {
            try { HukoriSurfaceCommit.close(transaction) } catch (cleanup: Throwable) { if (error !== cleanup) error.addSuppressed(cleanup) }
            throw error
        }
        suspendCoroutine<Result<Unit>> { continuation ->
            HukoriSurfaceCommit.apply(transaction, surfaceIo, ui) { continuation.resume(it) }
        }.getOrThrow()
    }
    override fun close() {
        checkUi(); closing = true; revision++
        if (excluding || externalLaunch) return
        val cleanup = HukoriCleanup()
        entries.keys.toList().asReversed().forEach { view -> cleanup.attempt { remove(view) } }
        if (entries.isEmpty() && !leaseClosed) cleanup.attempt { lease.close(); leaseClosed = true; blurRequests.clear() }
        cleanup.finish()
        changed()
    }

    private companion object {
        // AOSP 8 WindowState and newer AccessibilityWindowAttributes use this
        // title, independently of LayoutParams.title. Resolve the exact member
        // once; the app host opens only this field before creating any windows.
        val accessibilityTitle by lazy {
            WindowManager.LayoutParams::class.java.getField("accessibilityTitle").apply {
                check(type == CharSequence::class.java) { "窗口无障碍标题契约不匹配" }
            }
        }
    }
}
