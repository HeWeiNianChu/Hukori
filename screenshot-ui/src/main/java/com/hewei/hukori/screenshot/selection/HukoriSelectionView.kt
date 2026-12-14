// SPDX-License-Identifier: GPL-3.0-only
// Ported from GestureEVO. See screenshot-ui/PROVENANCE.md for upstream hashes and adaptations.
package com.hewei.hukori.screenshot.selection

import com.hewei.hukori.screenshot.R
import com.hewei.hukori.screenshot.databinding.HukoriScreenshotFunctionsBinding
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PathEffect
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewConfiguration
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnPreDraw
import androidx.core.view.updateLayoutParams
import android.graphics.drawable.GradientDrawable
import android.widget.TextView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class HukoriSelectionView : ConstraintLayout {
    private val ownerLooper=Looper.myLooper()
    constructor(context: Context) : super(context) {
        init()
    }

    constructor(context: Context, attrs: AttributeSet) : super(context, attrs) {
        init()
    }

    constructor(context: Context, attrs: AttributeSet, defStyleAttr: Int) : super(
        context,
        attrs,
        defStyleAttr
    ) {
        init()
    }

    private lateinit var screenshotFab: FloatingActionButton
    private lateinit var fluidRippleView: HukoriFluidRippleView
    private var hintPill: TextView? = null
    private var functionItemBinding: HukoriScreenshotFunctionsBinding? = null
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(64, 0, 0, 0)
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val touchSlop by lazy { ViewConfiguration.get(context).scaledTouchSlop.toFloat() }
    private var isDraggingFabTouchArea = false
    private var interactionEnabled = true
    var edgeBackEnabled = true

    val dragSelectRect: Rect = Rect()
    private val dragSelectPaint: Paint = Paint()
    private val dragSelectFillPaint: Paint = Paint()
    private val dragSelectShrunkRect = RectF()
    private var isDrawingPath = false
    private var isAdjustingEdge = false
    var needDoubleCheck = true
    var haptics = false
    private var fabLongPress: Runnable? = null
    private var released = false
    private val palette by lazy { SelectionPalette(context) }
    private var selectedEdge = Edge.NONE

    var inspireViewCallBack = object : HukoriSelectionCallback {}

    private enum class Edge {
        NONE, LEFT, TOP, RIGHT, BOTTOM,
        TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
    }

    private fun init() {
        setBackgroundColor(Color.TRANSPARENT)
        isSoundEffectsEnabled=false

        // Initialize FAB, pinned to bottom-right with safe-area insets
        screenshotFab = FloatingActionButton(context).apply {
            isSoundEffectsEnabled=false
            id = generateViewId()
            setImageResource(R.drawable.hukori_screenshot_ic_fullscreen_24)
            contentDescription = "截取屏幕；长按保存全屏"
            backgroundTintList = ColorStateList.valueOf(palette.primaryColor)
            imageTintList = ColorStateList.valueOf(Color.WHITE)

            layoutParams = LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT
            ).apply {
                endToEnd = LayoutParams.PARENT_ID
                bottomToBottom = LayoutParams.PARENT_ID
                marginEnd = dp2px(16f).toInt()
                bottomMargin = dp2px(16f).toInt()
            }
        }
        addView(screenshotFab)
        setupFabTouchListener()

        val hint = TextView(context).apply {
            id = generateViewId()
            text = "拖动框选截图区域，点击右下角截取全屏"
            textSize = 13f
            setTextColor(Color.WHITE)
            setPadding(dp2px(14f).toInt(), dp2px(7f).toInt(), dp2px(14f).toInt(), dp2px(7f).toInt())
            background = GradientDrawable().apply {
                setColor(Color.argb(175, 24, 28, 36))
                cornerRadius = dp2px(18f)
            }
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topToTop = LayoutParams.PARENT_ID
                startToStart = LayoutParams.PARENT_ID
                endToEnd = LayoutParams.PARENT_ID
                topMargin = dp2px(20f).toInt()
            }
        }
        hintPill = hint
        addView(hint)

        val baseFabBottom = dp2px(16f).toInt()
        val baseFabEnd = dp2px(16f).toInt()
        val baseHintTop = dp2px(16f).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            screenshotFab.updateLayoutParams<LayoutParams> {
                bottomMargin = baseFabBottom + bars.bottom
                marginEnd = baseFabEnd + bars.right
            }
            hint.updateLayoutParams<LayoutParams> {
                topMargin = baseHintTop + bars.top
            }
            insets
        }
        ViewCompat.requestApplyInsets(this)

        fluidRippleView = HukoriFluidRippleView(context).apply {
            id = generateViewId()
            elevation = dp2px(24f)
        }
        addView(
            fluidRippleView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
                startToStart = LayoutParams.PARENT_ID
                endToEnd = LayoutParams.PARENT_ID
                topToTop = LayoutParams.PARENT_ID
                bottomToBottom = LayoutParams.PARENT_ID
            }
        )

        // Dashed selection rectangle paint
        dragSelectPaint.apply {
            style = Paint.Style.STROKE
            strokeWidth = dragSelectPaintWidthHalf * 2
            val effects: PathEffect = DashPathEffect(floatArrayOf(10f, 20f), 0f)
            pathEffect = effects
            isAntiAlias = true
            strokeCap = Paint.Cap.ROUND
        }

        dragSelectFillPaint.apply {
            style = Paint.Style.FILL
            isAntiAlias = true
        }

        refreshDynamicColors()
    }

    fun refreshDynamicColors() {
        val applyColors = {
            palette.refreshTheme()
            val primary = palette.primaryColor
            dragSelectPaint.color = primary
            handleStrokePaint.color = primary
            handleStrokePaint.strokeWidth = dp2px(2f)
            if (::screenshotFab.isInitialized) {
                screenshotFab.backgroundTintList = ColorStateList.valueOf(primary)
            }
            dragSelectFillPaint.color = Color.argb(
                46,
                Color.red(primary),
                Color.green(primary),
                Color.blue(primary)
            )
            functionItemBinding?.let { applyFunctionItemTheme(it) }
            if (::fluidRippleView.isInitialized) {
                fluidRippleView.applyAppearance()
            }
            invalidate()
        }
        if (Looper.myLooper() === ownerLooper) {
            applyColors()
        } else {
            post { applyColors() }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshDynamicColors()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (oldw > 0 && oldh > 0 && (w != oldw || h != oldh)) {
            clear(); screenshotFab.visibility = VISIBLE
            screenshotFab.translationX = 0f; screenshotFab.translationY = 0f
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (isDrawingPath) {
            val halfStroke = dragSelectPaintWidthHalf
            dragSelectShrunkRect.apply {
                left =
                    minOf(dragSelectRect.left, dragSelectRect.right) - halfStroke
                top =
                    minOf(dragSelectRect.top, dragSelectRect.bottom) - halfStroke
                right =
                    maxOf(dragSelectRect.left, dragSelectRect.right) + halfStroke
                bottom =
                    maxOf(dragSelectRect.top, dragSelectRect.bottom) + halfStroke
            }
            // Subtle outer dim scrim around selection
            val w = width.toFloat(); val h = height.toFloat()
            val r = dragSelectShrunkRect
            canvas.drawRect(0f, 0f, w, r.top.coerceAtLeast(0f), scrimPaint)
            canvas.drawRect(0f, r.bottom.coerceAtMost(h), w, h, scrimPaint)
            canvas.drawRect(0f, r.top.coerceAtLeast(0f), r.left.coerceAtLeast(0f), r.bottom.coerceAtMost(h), scrimPaint)
            canvas.drawRect(r.right.coerceAtMost(w), r.top.coerceAtLeast(0f), w, r.bottom.coerceAtMost(h), scrimPaint)

            val cornerRadius = dp2px(8f)
            canvas.drawRoundRect(dragSelectShrunkRect, cornerRadius, cornerRadius, dragSelectFillPaint)
            canvas.drawRoundRect(dragSelectShrunkRect, cornerRadius, cornerRadius, dragSelectPaint)

            // Draw 4 corner and 4 edge resize handles
            val hr = dp2px(5.5f)
            val cx = (r.left + r.right) * 0.5f
            val cy = (r.top + r.bottom) * 0.5f
            val handlePoints = arrayOf(
                r.left to r.top, r.right to r.top, r.left to r.bottom, r.right to r.bottom,
                cx to r.top, cx to r.bottom, r.left to cy, r.right to cy,
            )
            for ((hx, hy) in handlePoints) {
                canvas.drawCircle(hx, hy, hr, handlePaint)
                canvas.drawCircle(hx, hy, hr, handleStrokePaint)
            }
        } else {
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
        }
    }

    override fun onDetachedFromWindow() {
        released = true
        fabLongPress?.let(screenshotFab::removeCallbacks)
        touchHandler.reset()
        functionItemBinding?.root?.animate()?.cancel()
        inspireViewCallBack = object : HukoriSelectionCallback {}
        super.onDetachedFromWindow()
        if (::fluidRippleView.isInitialized) fluidRippleView.stopImmediate()
    }


    private fun showFunctionItem() {
        val entering = functionItemBinding?.root?.visibility != VISIBLE
        val screenWidth = width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val screenHeight = height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels

        if (functionItemBinding == null) {
            functionItemBinding = HukoriScreenshotFunctionsBinding.inflate(LayoutInflater.from(context))
            with(functionItemBinding!!) {
                applyFunctionItemTheme(this)
                addView(root)
                checkSelect.setOnClickListener {
                    inspireViewCallBack.onDragUp(Rect(dragSelectRect))
                }
                cancelSelect.setOnClickListener {
                    inspireViewCallBack.onDragCancel()
                }
            }
        }

        // Calculate position and ensure it stays within screen bounds
        functionItemBinding?.root?.measure(
            MeasureSpec.makeMeasureSpec(screenWidth, MeasureSpec.AT_MOST),
            MeasureSpec.makeMeasureSpec(screenHeight, MeasureSpec.AT_MOST)
        )
        val itemWidth = functionItemBinding?.root?.measuredWidth?.toFloat()?.takeIf { it > 0 }
            ?: dp2px(160f)
        val itemHeight = functionItemBinding?.root?.measuredHeight?.toFloat()?.takeIf { it > 0 }
            ?: dp2px(80f)

        val gap = dp2px(10f)
        val belowY = dragSelectRect.bottom + gap
        val aboveY = dragSelectRect.top - gap - itemHeight
        val fitsBelow = belowY + itemHeight <= screenHeight - gap
        val fitsAbove = aboveY >= gap
        val placeInsideScreen = !fitsBelow && !fitsAbove

        val xPos = (if (placeInsideScreen) {
            (screenWidth - itemWidth) / 2f
        } else {
            dragSelectRect.right - itemWidth + dp2px(20f)
        }).coerceIn(0f, max(0f, screenWidth - itemWidth))
        val yPos = (if (placeInsideScreen) {
            screenHeight * FALLBACK_PANEL_CENTER_Y_RATIO - itemHeight / 2f
        } else if (fitsBelow) {
            belowY
        } else {
            aboveY
        }).coerceIn(0f, max(0f, screenHeight - itemHeight))

        // Set position and display
        functionItemBinding?.root?.apply {
            x = xPos
            y = yPos
            animate().cancel()
            visibility = VISIBLE
            if (entering) { alpha = 0f; animate().alpha(1f).setDuration(160).start() } else alpha = 1f
        }
    }

    private fun applyFunctionItemTheme(binding: HukoriScreenshotFunctionsBinding) {
        val surface = palette.surfaceContainerHighColor
        val itemSurface = palette.surfaceContainerHighestColor
        val onSurfaceVariant = palette.onSurfaceVariantColor
        val outline = palette.outlineColor
        val tint = ColorStateList.valueOf(onSurfaceVariant)

        binding.root.setCardBackgroundColor(surface)

        val buttons = listOf(
            binding.cancelSelect,
            binding.checkSelect
        )
        buttons.forEach { button ->
            button.isSoundEffectsEnabled=false
            button.imageTintList = tint
            button.setBackgroundColor(Color.TRANSPARENT)
        }
    }

    private fun hideFunctionItem() {
        functionItemBinding?.let {
            // Capture must hide controls immediately so they never enter the resulting image.
            it.root.animate().cancel()
            it.root.visibility = INVISIBLE
        }
    }

    private fun removeFunctionItem() {
        functionItemBinding?.let {
            it.root.animate().cancel()
            it.root.visibility = GONE
            removeView(it.root)
            functionItemBinding = null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupFabTouchListener() {
        var fabInitialX = 0f
        var fabInitialY = 0f
        var touchInitialX = 0f
        var touchInitialY = 0f
        var longPressTriggered = false
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        val longPressRunnable = Runnable {
            if (!interactionEnabled || released || !isAttachedToWindow) return@Runnable
            longPressTriggered = true
            inspireViewCallBack.onSessionCaptureRequested {
                inspireViewCallBack.onSaveImage(Rect(0, 0, width, height), false)
            }
        }
        fabLongPress = longPressRunnable
        screenshotFab.setOnTouchListener { view, event ->
            if (!interactionEnabled) return@setOnTouchListener true
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    isDraggingFabTouchArea = true
                    longPressTriggered = false
                    view.removeCallbacks(longPressRunnable)
                    view.postDelayed(longPressRunnable, longPressTimeout)
                    touchInitialX = event.rawX
                    touchInitialY = event.rawY
                    fabInitialX = view.x
                    fabInitialY = view.y
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val moveThreshold = touchSlop
                    val dx = event.rawX - touchInitialX
                    val dy = event.rawY - touchInitialY

                    if (isDraggingFabTouchArea && (Math.abs(dx) > moveThreshold || Math.abs(dy) > moveThreshold)) {
                        view.removeCallbacks(longPressRunnable)
                        var newX = fabInitialX + dx
                        var newY = fabInitialY + dy

                        newX = newX.coerceIn(0f, max(0f, width - view.width.toFloat()))
                        newY = newY.coerceIn(0f, max(0f, height - view.height.toFloat()))

                        view.x = newX
                        view.y = newY
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    view.removeCallbacks(longPressRunnable)
                    val dx = event.rawX - touchInitialX
                    val dy = event.rawY - touchInitialY
                    val moveThreshold = touchSlop

                    if (abs(dx) < moveThreshold && abs(dy) < moveThreshold) {
                        if (!longPressTriggered) {
                            inspireViewCallBack.onSessionCaptureRequested {
                                clickShoot()
                            }
                        }
                    }
                    isDraggingFabTouchArea = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    view.removeCallbacks(longPressRunnable)
                    isDraggingFabTouchArea = false
                    true
                }

                else -> false
            }
        }

    }

    private val touchHandler = TouchHandler()

    @SuppressLint("ClickableViewAccessibility")
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (!interactionEnabled || released) return true
        if (touchHandler.isEdgeBacking) {
            return touchHandler.handleTouchEvent(event)
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (isTouchInsideFunctionItem(event.x, event.y)) {
            return false
        }
        return super.onInterceptTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    // The delegated touch handler calls performClick before its text-box tap callback.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactionEnabled) return true
        if (isTouchInsideFunctionItem(event.x, event.y)) return true
        return touchHandler.handleTouchEvent(event)
    }

    private fun isTouchInsideFunctionItem(x: Float, y: Float): Boolean {
        val functionView = functionItemBinding?.root ?: return false
        if (functionView.visibility != VISIBLE) return false
        return x >= functionView.x &&
                x <= functionView.x + functionView.width &&
                y >= functionView.y &&
                y <= functionView.y + functionView.height
    }

    private fun detectEdge(x: Float, y: Float): Edge {
        if (dragSelectRect.isEmpty) return Edge.NONE
        val edgeDetectionThreshold = maxOf(dp2px(20f), dp2px(EDGE_BACK_ZONE_DP))
        val inVerticalRange = y >= (dragSelectRect.top - edgeDetectionThreshold) &&
                y <= (dragSelectRect.bottom + edgeDetectionThreshold)
        val inHorizontalRange = x >= (dragSelectRect.left - edgeDetectionThreshold) &&
                x <= (dragSelectRect.right + edgeDetectionThreshold)

        val nearLeft = inVerticalRange && abs(x - dragSelectRect.left) < edgeDetectionThreshold
        val nearRight = inVerticalRange && abs(x - dragSelectRect.right) < edgeDetectionThreshold
        val nearTop = inHorizontalRange && abs(y - dragSelectRect.top) < edgeDetectionThreshold
        val nearBottom = inHorizontalRange && abs(y - dragSelectRect.bottom) < edgeDetectionThreshold

        return when {
            nearLeft && nearTop -> Edge.TOP_LEFT
            nearRight && nearTop -> Edge.TOP_RIGHT
            nearLeft && nearBottom -> Edge.BOTTOM_LEFT
            nearRight && nearBottom -> Edge.BOTTOM_RIGHT
            nearLeft -> Edge.LEFT
            nearRight -> Edge.RIGHT
            nearTop -> Edge.TOP
            nearBottom -> Edge.BOTTOM
            else -> Edge.NONE
        }
    }

    private fun adjustEdge(x: Float, y: Float) {
        val newX = x.coerceIn(0f, width.toFloat())
        val newY = y.coerceIn(0f, height.toFloat())

        when (selectedEdge) {
            Edge.LEFT -> dragSelectRect.left = newX.toInt()
            Edge.RIGHT -> dragSelectRect.right = newX.toInt()
            Edge.TOP -> dragSelectRect.top = newY.toInt()
            Edge.BOTTOM -> dragSelectRect.bottom = newY.toInt()
            Edge.TOP_LEFT -> {
                dragSelectRect.left = newX.toInt()
                dragSelectRect.top = newY.toInt()
            }

            Edge.TOP_RIGHT -> {
                dragSelectRect.right = newX.toInt()
                dragSelectRect.top = newY.toInt()
            }

            Edge.BOTTOM_LEFT -> {
                dragSelectRect.left = newX.toInt()
                dragSelectRect.bottom = newY.toInt()
            }

            Edge.BOTTOM_RIGHT -> {
                dragSelectRect.right = newX.toInt()
                dragSelectRect.bottom = newY.toInt()
            }

            Edge.NONE -> {}
        }
    }

    fun clear() {
        touchHandler.reset()
        isDrawingPath = false
        isAdjustingEdge = false
        dragSelectRect.setEmpty()
        hintPill?.visibility = VISIBLE
        if (::fluidRippleView.isInitialized) fluidRippleView.stopImmediate()
        removeFunctionItem()
        invalidate()
    }

    private fun clickShoot() {
        val fullScreenRect = Rect(0, 0, width, height)
        if (!needDoubleCheck) {
            inspireViewCallBack.onDragUp(fullScreenRect)
            return
        }
        touchHandler.reset()
        dragSelectRect.set(fullScreenRect)
        isDrawingPath = true
        hintPill?.visibility = GONE
        showScreenShotFab(INVISIBLE)
        inspireViewCallBack.onSelectionStarted()
        inspireViewCallBack.onDragMove(Rect(fullScreenRect))
        showFunctionItem()
        invalidate()
    }

    fun captureFullScreen() {
        screenshotFab.visibility = INVISIBLE
        // Full-screen selection needs measured bounds, not a timed animation wait.
        doOnPreDraw {
            inspireViewCallBack.onSessionCaptureRequested {
                clickShoot()
            }
        }
    }

    fun showScreenShotFab(visibility: Int): Boolean {
        if (Looper.myLooper() !== ownerLooper) return post { showScreenShotFab(visibility) }
        if (screenshotFab.visibility != visibility) {
            screenshotFab.visibility = visibility
        }
        return true
    }

    fun reSelect() {
        needDoubleCheck = true
        isDrawingPath = true
        hintPill?.visibility = GONE
        showFunctionItem()
        invalidate()
        showScreenShotFab(VISIBLE)
    }

    fun setInteractionEnabled(enabled: Boolean, keepControlsVisible: Boolean = false): Boolean {
        if (Looper.myLooper() !== ownerLooper) return post { setInteractionEnabled(enabled, keepControlsVisible) }
        interactionEnabled = enabled
        if (!enabled && !keepControlsVisible) {
            hideFunctionItem()
            showScreenShotFab(INVISIBLE)
        }
        return true
    }

    private inner class TouchHandler {
        private var isMovingRect = false
        private var moveStartX = 0f
        private var moveStartY = 0f
        private var originalRect = Rect()
        private var downX = 0f
        private var downY = 0f
        private var touchCancel = false
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        var isEdgeBacking = false
            private set
        private var edgeBackSide: EdgeSide? = null
        private var edgeBackDownX = 0f

        fun reset() {
            isMovingRect = false
            isAdjustingEdge = false
            selectedEdge = Edge.NONE
            touchCancel = true
            activePointerId = MotionEvent.INVALID_POINTER_ID
            stopEdgeBack(immediate = true)
        }

        private fun isInsideRect(x: Float, y: Float): Boolean {
            val padding = maxOf(dp2px(20f), dp2px(EDGE_BACK_ZONE_DP)).toInt()
            val innerRect = Rect(
                dragSelectRect.left + padding,
                dragSelectRect.top + padding,
                dragSelectRect.right - padding,
                dragSelectRect.bottom - padding
            )
            return if (innerRect.width() > 0 && innerRect.height() > 0) {
                innerRect.contains(x.toInt(), y.toInt())
            } else {
                false
            }
        }

        private fun isTouchInSelectionArea(x: Float, y: Float): Boolean {
            if (isTouchInsideFunctionItem(x, y)) {
                return true
            }
            val touchX = x.toInt()
            val touchY = y.toInt()
            if (!dragSelectRect.isEmpty) {
                if (detectEdge(x, y) != Edge.NONE) {
                    return true
                }
                if (isInsideRect(x, y) || dragSelectRect.contains(touchX, touchY)) {
                    return true
                }
            }
            return false
        }

        fun handleTouchEvent(event: MotionEvent): Boolean {
            if (isDraggingFabTouchArea) return false

            when (event.action and MotionEvent.ACTION_MASK) {
                MotionEvent.ACTION_DOWN -> {
                    touchCancel = false
                    activePointerId = event.getPointerId(0)
                    val x = event.x
                    val y = event.y
                    val inSelection = isTouchInSelectionArea(x, y)
                    if (!inSelection && tryStartEdgeBack(x, y)) return true
                    startSelection(x, y)
                }

                MotionEvent.ACTION_POINTER_DOWN -> {
                    // Ignore secondary fingers while keeping activePointerId pinned to finger 0.
                }

                MotionEvent.ACTION_MOVE -> {
                    val idx = if (activePointerId != MotionEvent.INVALID_POINTER_ID) event.findPointerIndex(activePointerId) else -1
                    if (idx < 0) return true
                    val x = event.getX(idx)
                    val y = event.getY(idx)
                    if (isEdgeBacking) {
                        fluidRippleView.updatePosition(x, y)
                        return true
                    }
                    if (!touchCancel) {
                        handleMove(x, y)
                    }
                }

                MotionEvent.ACTION_POINTER_UP -> {
                    val idx = event.actionIndex
                    if (event.getPointerId(idx) == activePointerId) {
                        val x = event.getX(idx)
                        activePointerId = MotionEvent.INVALID_POINTER_ID
                        if (isEdgeBacking) {
                            finishEdgeBack(x)
                        } else if (!touchCancel) {
                            handleUp()
                        }
                    }
                }

                MotionEvent.ACTION_UP -> {
                    val idx = if (activePointerId != MotionEvent.INVALID_POINTER_ID) event.findPointerIndex(activePointerId) else -1
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (idx < 0) return true
                    if (isEdgeBacking) {
                        finishEdgeBack(event.getX(idx))
                        return true
                    }
                    if (!touchCancel) {
                        handleUp()
                    }
                }

                MotionEvent.ACTION_CANCEL -> {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    if (isEdgeBacking) {
                        stopEdgeBack(immediate = false)
                        return true
                    }
                    isMovingRect = false
                    isAdjustingEdge = false
                    selectedEdge = Edge.NONE
                    touchCancel = true
                    if (needDoubleCheck && !dragSelectRect.isEmpty) {
                        showFunctionItem()
                        invalidate()
                    }
                }
            }
            return true
        }

        private fun detectBackEdge(x: Float): EdgeSide? {
            val zone = dp2px(EDGE_BACK_ZONE_DP)
            val viewWidth = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            return when {
                x <= zone -> EdgeSide.LEFT
                x >= viewWidth - zone -> EdgeSide.RIGHT
                else -> null
            }
        }

        private fun tryStartEdgeBack(x: Float, y: Float): Boolean {
            if (!edgeBackEnabled) return false
            val side = detectBackEdge(x) ?: return false
            isEdgeBacking = true
            edgeBackSide = side
            edgeBackDownX = x
            fluidRippleView.applyAppearance()
            fluidRippleView.startFluidRipple(side, x, y)
            return true
        }

        private fun finishEdgeBack(x: Float) {
            val inward = when (edgeBackSide) {
                EdgeSide.LEFT -> x - edgeBackDownX
                EdgeSide.RIGHT -> edgeBackDownX - x
                else -> 0f
            }
            val committed = inward >= fluidRippleView.commitDistancePx
            stopEdgeBack(immediate = false)
            if (committed) {
                if (haptics) performHapticFeedback(if(android.os.Build.VERSION.SDK_INT>=30)
                    android.view.HapticFeedbackConstants.GESTURE_END else android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                inspireViewCallBack.onDragCancel()
            }
        }

        private fun stopEdgeBack(immediate: Boolean) {
            if (!isEdgeBacking) {
                if (immediate) fluidRippleView.stopImmediate()
                return
            }
            if (immediate) {
                fluidRippleView.stopImmediate()
            } else {
                fluidRippleView.stopFluidRipple()
            }
            isEdgeBacking = false
            edgeBackSide = null
        }

        private fun startSelection(x: Float, y: Float) {
            isDrawingPath = true
            hintPill?.visibility = GONE
            if (needDoubleCheck && !dragSelectRect.isEmpty) {
                selectedEdge = detectEdge(x, y)
                isAdjustingEdge = selectedEdge != Edge.NONE
                if (!isAdjustingEdge && (isInsideRect(x, y) || dragSelectRect.contains(x.toInt(), y.toInt()))) {
                    isMovingRect = true
                    moveStartX = x
                    moveStartY = y
                    originalRect.set(dragSelectRect)
                }
            }

            val isNewSelection = !isAdjustingEdge && !isMovingRect
            if (isNewSelection) {
                if (needDoubleCheck) inspireViewCallBack.onSelectionStarted()
                downX = x.coerceIn(0f, width.toFloat())
                downY = y.coerceIn(0f, height.toFloat())
                dragSelectRect.set(downX.toInt(), downY.toInt(), downX.toInt(), downY.toInt())
            }
            hideFunctionItem()
            showScreenShotFab(INVISIBLE)
        }

        private fun handleMove(x: Float, y: Float) {
            when {
                isMovingRect -> moveEntireRect(x, y)
                isAdjustingEdge -> adjustEdge(x, y)
                else -> createNewRect(x, y)
            }
            if (needDoubleCheck) {
                inspireViewCallBack.onDragMove(Rect(dragSelectRect))
            }
            invalidate()
        }

        private fun moveEntireRect(x: Float, y: Float) {
            val dx = x - moveStartX
            val dy = y - moveStartY

            var newLeft = (originalRect.left + dx).toInt()
            var newTop = (originalRect.top + dy).toInt()
            var newRight = (originalRect.right + dx).toInt()
            var newBottom = (originalRect.bottom + dy).toInt()

            // Ensure rectangle stays within view bounds
            if (newLeft < 0) {
                newRight = originalRect.width()
                newLeft = 0
            } else if (newRight > width) {
                newLeft = width - originalRect.width()
                newRight = width
            }

            if (newTop < 0) {
                newBottom = originalRect.height()
                newTop = 0
            } else if (newBottom > height) {
                newTop = height - originalRect.height()
                newBottom = height
            }

            dragSelectRect.set(newLeft, newTop, newRight, newBottom)
        }

        private fun createNewRect(x: Float, y: Float) {
            val dragSelectX = x.coerceIn(0f, width.toFloat())
            val dragSelectY = y.coerceIn(0f, height.toFloat())

            dragSelectRect.set(
                min(downX, dragSelectX).toInt(),
                min(downY, dragSelectY).toInt(),
                max(downX, dragSelectX).toInt(),
                max(downY, dragSelectY).toInt()
            )
        }

        private fun handleUp() {
            val l = minOf(dragSelectRect.left, dragSelectRect.right)
            val t = minOf(dragSelectRect.top, dragSelectRect.bottom)
            val r = maxOf(dragSelectRect.left, dragSelectRect.right)
            val b = maxOf(dragSelectRect.top, dragSelectRect.bottom)
            dragSelectRect.set(l, t, r, b)

            val tooSmallWidth = rectTooSmallWidth(dragSelectRect)
            val tooSmallHeight = rectTooSmallHeight(dragSelectRect)
            val isClick = tooSmallHeight && tooSmallWidth
            if (needDoubleCheck && !isClick) {
                isMovingRect = false
                if (isAdjustingEdge) {
                    isAdjustingEdge = false
                    selectedEdge = Edge.NONE
                }
                showFunctionItem()
                inspireViewCallBack.onDragMove(Rect(dragSelectRect))
                invalidate()
            } else {
                inspireViewCallBack.onDragUp(Rect(dragSelectRect))
            }
        }

    }

    private val dragSelectPaintWidthHalf: Float get() = dp2px(3f) / 2f
    private val dragSelectClickThreshold: Float get() = dp2px(20f)

    fun rectTooSmallWidth(rect: Rect): Boolean {
        return rect.width() < dragSelectClickThreshold
    }

    fun rectTooSmallHeight(rect: Rect): Boolean {
        return rect.height() < dragSelectClickThreshold
    }

    companion object {
        private const val FALLBACK_PANEL_CENTER_Y_RATIO = 0.65f
        private const val EDGE_BACK_ZONE_DP = 24f
    }
}

interface HukoriSelectionCallback {
    fun onSessionCaptureRequested(onCaptured: () -> Unit = {}) { onCaptured() }
    fun onSelectionStarted() {}
    fun onDragUp(dragSelectRect: Rect) {}
    fun onDragMove(dragSelectRect: Rect) {}
    fun onDragCancel() {}
    fun onSaveImage(dragSelectRect: Rect, isPress: Boolean) {}
}
