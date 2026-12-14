package com.hewei.hukori.screenshot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import com.hewei.hukori.model.ScreenshotFeedback
import com.hewei.hukori.model.ScreenshotResult
import java.util.concurrent.Executor

/** Feedback happens after the saved result. A failure cannot turn a committed image into a retry. */
internal class ScreenshotFeedbackWindow(
    private val context: Context, private val module: Context, private val type: Int,
    private val io: Executor, private val onClosed: () -> Unit = {},
) : AutoCloseable {
    private val main = Handler(Looper.myLooper() ?: error("Window Looper required"))
    private val manager = context.getSystemService(WindowManager::class.java)
    private val views = ArrayList<View>()
    private val platformRemoved = HashSet<View>()
    private var flashView: View? = null
    private var image: ManagedBitmap? = null
    private var motion: ScreenshotPreviewView? = null
    private var previewParams: WindowManager.LayoutParams? = null
    private var enableInput: Runnable? = null
    private var flashRetiring = false
    private var fading = false
    private var closing = false
    private var closed = false
    private var showing = false
    private val waiters = ArrayList<(Result<Unit>) -> Unit>()
    private val finish = Runnable { fadeOut() }
    private fun pause() { main.removeCallbacks(finish) }
    private fun hold() {
        pause()
        if (!fading && !closing && !closed) main.postDelayed(finish, 3000)
    }
    private fun failure(error: Throwable) {
        android.util.Log.e("HukoriScreenshot", "Saved image feedback unavailable", error)
        // Avoid reentering ViewRoot during layout, draw or internal-insets callbacks.
        main.post { hideAndClose {} }
    }
    private fun disableInput() {
        enableInput?.let(main::removeCallbacks); enableInput = null
        motion?.close()
        val preview = motion ?: return
        val params = previewParams ?: return
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (preview.isAttachedToWindow) runCatching { manager.updateViewLayout(preview, params) }
            .onFailure { android.util.Log.e("HukoriScreenshot", "Preview input cleanup", it) }
    }
    private fun fadeOut() {
        if (fading || closing || closed) return
        fading = true; pause(); disableInput()
        val targets = views.filter { it !== flashView }
        if (!ValueAnimator.areAnimatorsEnabled() || targets.isEmpty()) { hideAndClose {}; return }
        var remaining = targets.size
        targets.forEach { view ->
            view.animate().alpha(0f).setDuration(180).withEndAction { if (--remaining == 0) hideAndClose {} }.start()
        }
    }
    fun show(feedback: ScreenshotFeedback, bitmap: ManagedBitmap?, saved: Boolean, result: ScreenshotResult? = null) {
        check(!showing && !closing && !closed && views.isEmpty())
        showing = true
        val options = feedback.effective()
        check(!options.sound && !options.vibration) { "Audio feedback belongs to the capture backend" }
        var moving = false
        try {
            // Keep the original per-window inset/gravity contracts on older Android releases.
            if (options.saveNotice) {
                val themed = screenshotContext(context, module)
                val palette = com.hewei.hukori.screenshot.selection.SelectionPalette(themed)
                val density = themed.resources.displayMetrics.density
                val statusBarInset = runCatching {
                    val id = themed.resources.getIdentifier("status_bar_height", "dimen", "android")
                    if (id > 0) themed.resources.getDimensionPixelSize(id) else (28 * density).toInt()
                }.getOrDefault((28 * density).toInt())
                val notice = TextView(themed).apply {
                    text = if (saved) "截图已保存" else "截图已生成"
                    setTextColor(palette.onSurfaceColor)
                    textSize = 14f
                    setPadding((18 * density).toInt(), (10 * density).toInt(), (18 * density).toInt(), (10 * density).toInt())
                    background = GradientDrawable().apply {
                        setColor(palette.surfaceContainerHighColor)
                        setStroke((1 * density).toInt().coerceAtLeast(1), palette.primaryColor)
                        cornerRadius = 18 * density
                    }
                }
                add(notice, WindowManager.LayoutParams(-2, -2, type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT)
                    .apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = statusBarInset + (14 * density).toInt() })
            }
            if (options.preview && bitmap != null && result != null) {
                image = requireNotNull(bitmap.acquire())
                val preview = ScreenshotPreviewView(screenshotContext(context, module), requireNotNull(image), result, options,
                    ::hold, ::pause, { hideAndClose {} }, ::failure)
                motion = preview
                val params = WindowManager.LayoutParams(-1, -1, type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT).apply {
                    gravity = Gravity.TOP or Gravity.LEFT
                    if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
                }
                previewParams = params
                // First publish an empty/rounded internal region, then enable its input channel.
                // Until that traversal has completed, the entire window remains NOT_TOUCHABLE.
                var requested = false
                preview.installTouchRegion {
                    if (!requested && !fading && !closing && !closed) {
                        requested = true
                        val enable = Runnable {
                            enableInput = null
                            if (!fading && !closing && !closed && preview.isAttachedToWindow) {
                                params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                                runCatching { manager.updateViewLayout(preview, params) }.onFailure(::failure)
                            }
                        }
                        enableInput = enable; main.post(enable)
                    }
                }
                add(preview, params); moving = true
            }
            if (options.flash && ValueAnimator.areAnimatorsEnabled()) {
                val flash = View(context).apply { setBackgroundColor(Color.WHITE); alpha = .6f }
                flashView = flash
                add(flash, WindowManager.LayoutParams(-1, -1, type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED, PixelFormat.TRANSLUCENT))
                flash.animate().alpha(0f).setDuration(180).withEndAction { retireFlash(flash) }.start()
            }
            if (!moving) hold()
        } finally { showing = false }
        if (views.isEmpty()) hideAndClose {}
    }
    private fun retireFlash(flash: View) {
        if (closing || closed || flash !in views) return
        flashRetiring = true
        SurfaceCommitBarrier.hide(listOf(flash), io, main) { hidden ->
            runCatching { remove(flash) }.onFailure { android.util.Log.e("HukoriScreenshot", "Flash removal failed; owner retained", it) }
            hidden.exceptionOrNull()?.let { android.util.Log.e("HukoriScreenshot", "Flash Surface retirement", it) }
            flashRetiring = false
            if (closing) hideRemaining()
            else if (views.isEmpty() && !showing) hideAndClose {}
        }
    }
    companion object {
        /** Runs on the encoder worker; the UI never holds the full screenshot. */
        fun thumbnail(source: android.graphics.Bitmap): ManagedBitmap {
            val scale = minOf(1f, 432f / source.width, 672f / source.height)
            val scaled = android.graphics.Bitmap.createScaledBitmap(source, (source.width * scale).toInt().coerceAtLeast(1), (source.height * scale).toInt().coerceAtLeast(1), true)
            return ManagedBitmap.from(if (scaled === source) requireNotNull(source.copy(android.graphics.Bitmap.Config.ARGB_8888, false)) else scaled)
        }
    }
    private fun add(view: View, params: WindowManager.LayoutParams) {
        HukoriScreenshotWindowInput.prepare(context, params)
        params.title = "HukoriScreenshotFeedback"
        views += view
        try { manager.addView(view, params) }
        catch (error: Throwable) { if (!view.isAttachedToWindow && view.parent == null) views.remove(view); throw error }
    }
    private fun remove(view: View) {
        if (view !in views) return
        view.animate().cancel()
        if (view !in platformRemoved) { manager.removeViewImmediate(view); platformRemoved += view }
        if (view is ScreenshotPreviewView) view.releaseTouchRegion()
        views.remove(view); platformRemoved.remove(view)
        if (flashView === view) flashView = null
    }
    fun hideAndClose(complete: (Result<Unit>) -> Unit) {
        if (closed) { complete(Result.success(Unit)); return }
        waiters += complete
        if (closing) return
        closing = true; pause(); disableInput()
        views.forEach { it.animate().cancel() }
        if (!flashRetiring) hideRemaining()
    }
    private fun hideRemaining() {
        SurfaceCommitBarrier.hide(views.toList(), io, main) { result ->
            val removal = runCatching { close() }
            val failure = result.exceptionOrNull() ?: removal.exceptionOrNull()
            if (failure != null && removal.exceptionOrNull() != null && failure !== removal.exceptionOrNull()) failure.addSuppressed(removal.exceptionOrNull()!!)
            val outcome = if (failure == null) Result.success(Unit) else Result.failure(failure)
            val callbacks = waiters.toList(); waiters.clear(); closing = false
            callbacks.forEach { callback -> runCatching { callback(outcome) }.onFailure {
                android.util.Log.e("HukoriScreenshot", "Feedback completion failed", it)
            } }
        }
    }
    override fun close() {
        if (closed) return
        pause(); disableInput()
        check(!flashRetiring) { "闪屏 Surface 尚未退出" }
        var failure: Throwable? = null
        fun attempt(block: () -> Unit) { try { block() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
        } }
        views.toList().forEach { view -> attempt { remove(view) } }
        // A failed platform removal still owns its preview. Retain it for explicit retry.
        if (views.isEmpty()) attempt { motion?.releaseTouchRegion(); motion = null; image?.close(); image = null }
        failure?.let { throw it }
        onClosed(); closed = true
    }
}
