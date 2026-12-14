package com.hewei.hukori.screenshot

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.os.Build
import android.os.Bundle
import android.view.Choreographer
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.model.ScreenshotCorner
import com.hewei.hukori.model.ScreenshotFeedback
import com.hewei.hukori.model.ScreenshotResult
import com.hewei.hukori.screenshot.selection.SelectionPalette

/** Borrows one bounded thumbnail. Frames exist only for entrance, return or dismissal motion. */
internal class ScreenshotPreviewView(
    context: Context, private val image: ManagedBitmap, private val result: ScreenshotResult,
    private val feedback: ScreenshotFeedback, private val settled: () -> Unit,
    private val touched: () -> Unit, private val dismissed: () -> Unit, private val failed: (Throwable) -> Unit,
) : View(context), AutoCloseable {
    private val density = resources.displayMetrics.density
    private val palette = SelectionPalette(context)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(72, 0, 0, 0)
        setShadowLayer(10f * density, 0f, 4f * density, Color.argb(96, 0, 0, 0))
    }
    private val backing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = palette.surfaceContainerHighColor or Color.BLACK }
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.primaryColor; style = Paint.Style.STROKE; strokeWidth = 1.6f * density
        strokeCap = Paint.Cap.ROUND
    }
    private var downX = 0f
    private var downY = 0f
    private var moved = false
    private val clip = Path(); private val border = Path(); private val box = RectF(); private val borderBox = RectF()
    private val regionClip = Region(); private val hitRegion = Region()
    private val location = IntArray(2)
    private var safe = ScreenshotPreviewMotion.Insets()
    private var axes: List<ScreenshotPreviewMotion.Axis>? = null
    private val offset = ScreenshotPreviewMotion.Axis(0f, 600f)
    private val configuration = ViewConfiguration.get(context)
    private val swipe = HukoriScreenshotSwipe(configuration.scaledTouchSlop.toFloat(), 20f * density,
        maxOf(configuration.scaledMinimumFlingVelocity.toFloat(), 500f * density))
    private var tracker: VelocityTracker? = null
    private var pointer = -1
    private var held = false
    private var returning = false
    private var exiting = false
    private var lastFrame = 0L
    private var posted = false
    private var stopped = false
    private var arrived = false
    private var reportedFailure = false
    private var touchRegion: HukoriScreenshotTouchRegion? = null
    private val interactive get() = arrived && !stopped && !exiting
    private val frame = Choreographer.FrameCallback { time ->
        posted = false
        guard {
            if (!stopped && axes != null) {
                val elapsed = if (lastFrame == 0L) 0f else ((time - lastFrame) / 1_000_000_000.0).toFloat()
                lastFrame = time
                var finished = true
                if (!arrived) requireNotNull(axes).forEach { if (!it.step(elapsed)) finished = false }
                else if (returning || exiting) finished = offset.step(elapsed)
                changed()
                if (exiting && (finished || box.right <= 0 || box.left >= width)) {
                    close(); dismissed()
                } else if (finished) {
                    if (!arrived) arrive()
                    else if (returning) { returning = false; lastFrame = 0; settled() }
                } else schedule()
            }
        }
    }
    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        contentDescription = "截图预览"
        systemUiVisibility = SYSTEM_UI_FLAG_LAYOUT_STABLE or SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }
    private inline fun guard(block: () -> Unit) {
        try { block() } catch (error: Throwable) { report(error) }
    }
    private fun report(error: Throwable) {
        if (reportedFailure) return
        reportedFailure = true; close(); failed(error)
    }
    fun installTouchRegion(ready: () -> Unit) {
        check(touchRegion == null)
        touchRegion = HukoriScreenshotTouchRegion(this, ::fillTouchRegion, ready, ::report)
    }
    private fun fillTouchRegion(region: Region) {
        if (!interactive) { region.setEmpty(); return }
        geometry()
        regionClip.set(0, 0, width, height)
        region.setPath(clip, regionClip)
    }
    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        guard {
            safe = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()).let {
                ScreenshotPreviewMotion.Insets(it.left.toFloat(), it.top.toFloat(), it.right.toFloat(), it.bottom.toFloat())
            } else {
                @Suppress("DEPRECATION") val bars = ScreenshotPreviewMotion.Insets(insets.systemWindowInsetLeft.toFloat(), insets.systemWindowInsetTop.toFloat(),
                    insets.systemWindowInsetRight.toFloat(), insets.systemWindowInsetBottom.toFloat())
                if (Build.VERSION.SDK_INT >= 28) insets.displayCutout?.let { cutout -> ScreenshotPreviewMotion.Insets(
                    maxOf(bars.left, cutout.safeInsetLeft.toFloat()), maxOf(bars.top, cutout.safeInsetTop.toFloat()),
                    maxOf(bars.right, cutout.safeInsetRight.toFloat()), maxOf(bars.bottom, cutout.safeInsetBottom.toFloat())) } ?: bars else bars
            }
            if (width > 0 && height > 0) configure()
        }
        return insets
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh); if (w > 0 && h > 0) guard { configure() }
    }
    private fun configure() {
        if (stopped) return
        val bitmap = image.requireBitmap()
        val destination = ScreenshotPreviewMotion.destination(width.toFloat(), height.toFloat(), bitmap.width, bitmap.height, density, safe,
            feedback.corner, feedback.marginX, feedback.marginY)
        getLocationOnScreen(location)
        val source = result.rectangle
        val from = listOf(source.left - location[0].toFloat(), source.top - location[1].toFloat(), source.width.toFloat(), source.height.toFloat(), 0f)
        val to = listOf(destination.left, destination.top, destination.width, destination.height, 16 * density)
        val animate = ValueAnimator.areAnimatorsEnabled()
        if (axes == null) axes = from.mapIndexed { index, value -> ScreenshotPreviewMotion.Axis(if (animate) value else to[index], if (index == 1) 350f else 600f) }
        axes!!.forEachIndexed { index, axis -> axis.target = to[index] }
        if (animate && !arrived) schedule() else {
            axes!!.forEachIndexed { index, axis -> axis.jumpTo(to[index]) }; changed(); arrive()
        }
    }
    private fun schedule() {
        if (!posted && !stopped && (!arrived || returning || exiting) && axes != null && isAttachedToWindow) {
            posted = true; Choreographer.getInstance().postFrameCallback(frame)
        }
    }
    private fun cancelFrame() {
        if (posted) Choreographer.getInstance().removeFrameCallback(frame)
        posted = false; lastFrame = 0
    }
    private fun arrive() {
        if (!arrived && !stopped) {
            arrived = true; lastFrame = 0; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            changed(); settled()
        }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow(); guard { requestApplyInsets(); if (width > 0) configure(); schedule() }
    }
    private fun geometry() {
        val value = axes ?: return
        val x = value[0].position + offset.position; val y = value[1].position
        box.set(x, y, x + value[2].position, y + value[3].position)
        clip.reset(); clip.addRoundRect(box, value[4].position, value[4].position, Path.Direction.CW)
    }
    private fun changed() {
        geometry(); invalidate()
        // Internal-insets is traversal driven, including an empty region at entrance/exit.
        if (touchRegion != null) requestLayout()
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (axes == null) return
        guard {
            geometry()
            val radius = requireNotNull(axes)[4].position
            canvas.drawRoundRect(box, radius, radius, shadowPaint)
            val save = canvas.save()
            try {
                canvas.clipPath(clip)
                canvas.drawRect(box, backing)
                canvas.drawBitmap(image.requireBitmap(), null, box, paint)
                // Keep the entire stroke inside the existing thumbnail footprint.
                val half = outline.strokeWidth / 2
                borderBox.set(box); borderBox.inset(half, half)
                val innerRadius = (radius - half).coerceAtLeast(0f)
                border.reset(); border.addRoundRect(borderBox, innerRadius, innerRadius, Path.Direction.CW)
                canvas.drawPath(border, outline)
            } finally { canvas.restoreToCount(save) }
        }
    }
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return false
        try {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                fillTouchRegion(hitRegion)
                if (!hitRegion.contains(event.x.toInt(), event.y.toInt())) return false
                cancelFrame(); returning = false; offset.jumpTo(offset.position)
                recycleTracker(); tracker = VelocityTracker.obtain(); pointer = event.getPointerId(0); held = true
                downX = event.x; downY = event.y; moved = false
                swipe.begin(event.x, event.y, offset.position); touched()
            }
            if (!held) return false
            tracker?.addMovement(event)
            val index = event.findPointerIndex(pointer)
            if (index >= 0 && (event.actionMasked == MotionEvent.ACTION_MOVE || event.actionMasked == MotionEvent.ACTION_UP)) {
                // InputDispatcher may batch a move and its reversal into one delivered event.
                for (sample in 0 until event.historySize) swipe.move(event.getHistoricalX(index, sample), event.getHistoricalY(index, sample))
            }
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (index < 0) release(true) else {
                        val x = event.getX(index); val y = event.getY(index)
                        if (kotlin.math.hypot((x - downX).toDouble(), (y - downY).toDouble()) > configuration.scaledTouchSlop) {
                            moved = true
                        }
                        offset.jumpTo(swipe.move(x, y)); changed()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val wasTap = !moved && index >= 0
                    if (index >= 0) offset.jumpTo(swipe.move(event.getX(index), event.getY(index)))
                    if (wasTap) {
                        openPreviewTarget()
                    }
                    if (!exiting) release(index < 0)
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> release(true)
            }
            return true
        } catch (error: Throwable) { report(error); return true }
    }
    private fun release(cancelled: Boolean) {
        tracker?.computeCurrentVelocity(1000, configuration.scaledMaximumFlingVelocity.toFloat())
        val vx = tracker?.getXVelocity(pointer) ?: 0f; val vy = tracker?.getYVelocity(pointer) ?: 0f
        val direction = swipe.release(vx, vy, cancelled)
        held = false; recycleTracker()
        if (direction != 0) dismiss(direction, vx) else {
            if (offset.position == 0f || !ValueAnimator.areAnimatorsEnabled()) {
                offset.jumpTo(0f); changed(); settled()
            } else { returning = true; offset.animateTo(0f, 0f); schedule() }
        }
    }
    private fun dismiss(direction: Int, velocity: Float) {
        if (!interactive) return
        exiting = true; returning = false; touched()
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        val value = requireNotNull(axes)
        val destination = if (direction > 0) width - value[0].position + 32 * density
            else -value[0].position - value[2].position - 32 * density
        offset.animateTo(destination, velocity); changed()
        if (ValueAnimator.areAnimatorsEnabled()) schedule() else { close(); dismissed() }
    }
    private fun resolvePreviewUri(): android.net.Uri? {
        result.mediaUri?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { android.net.Uri.parse(raw) }.getOrNull()?.let { return it }
        }
        val filePath = result.path?.takeIf { it.isNotBlank() }
        if (filePath != null) {
            val file = java.io.File(filePath).takeIf { it.exists() }
            if (file != null) {
                runCatching {
                    androidx.core.content.FileProvider.getUriForFile(context, "com.hewei.hukori.share", file)
                }.getOrNull()?.let { return it }
            }
        }
        result.uri.takeIf { it.isNotBlank() }?.let { raw ->
            return runCatching { android.net.Uri.parse(raw) }.getOrNull()
        }
        return null
    }
    private fun canOpenPreviewTarget(): Boolean {
        val filePath = result.path
        return !result.mediaUri.isNullOrBlank() ||
            result.uri.isNotBlank() ||
            (!filePath.isNullOrBlank() && java.io.File(filePath).exists())
    }
    private fun openPreviewTarget() {
        val targetUri = resolvePreviewUri() ?: return
        val mime = result.mimeType.ifBlank { "image/*" }
        val launched = runCatching {
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(targetUri, mime)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
        }.isSuccess
        if (launched) {
            dismiss(if (feedback.corner == ScreenshotCorner.TOP_RIGHT || feedback.corner == ScreenshotCorner.BOTTOM_RIGHT) 1 else -1, 0f)
        }
    }
    private fun recycleTracker() { tracker?.recycle(); tracker = null; pointer = -1 }
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (!interactive) { info.isVisibleToUser = false; return }
        geometry()
        val bounds = Rect(); box.roundOut(bounds); info.setBoundsInParent(bounds)
        getLocationOnScreen(location); bounds.offset(location[0], location[1]); info.setBoundsInScreen(bounds)
        val canOpen = canOpenPreviewTarget()
        info.isClickable = canOpen
        if (canOpen) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "打开截图"))
        }
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_DISMISS, "关闭预览"))
    }
    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (!interactive) return false
        if (action == AccessibilityNodeInfo.ACTION_CLICK && canOpenPreviewTarget()) {
            guard { touched(); openPreviewTarget() }
            return true
        }
        if (action == AccessibilityNodeInfo.ACTION_DISMISS) {
            guard { dismiss(if (feedback.corner == ScreenshotCorner.TOP_RIGHT || feedback.corner == ScreenshotCorner.BOTTOM_RIGHT) 1 else -1, 0f) }
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }
    override fun close() {
        if (stopped) return
        stopped = true; held = false; returning = false
        cancelFrame(); recycleTracker(); importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // Keep an empty region until actual removal, including a failed platform removal.
        changed()
    }
    fun releaseTouchRegion() { close(); touchRegion?.close(); touchRegion = null }
    override fun onDetachedFromWindow() { guard { releaseTouchRegion() }; super.onDetachedFromWindow() }
}
