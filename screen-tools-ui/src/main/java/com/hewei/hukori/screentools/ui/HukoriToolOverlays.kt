package com.hewei.hukori.screentools.ui

import android.graphics.Color
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** Child panels share the one authenticated window's user, display, UID and window type. */
class HukoriToolOverlays(val root: FrameLayout, private val changed: () -> Unit = {}) : AutoCloseable {
    private val entries = ArrayList<HukoriToolPopup>()
    private var closed = false
    internal fun retain(popup: HukoriToolPopup) {
        check(!closed && entries.size < 8) { "工具面板数量超过预算" }
        check(popup !in entries)
        entries.add(popup)
    }
    internal fun attach(popup: HukoriToolPopup, layer: View) {
        check(!closed && popup in entries)
        root.addView(layer, FrameLayout.LayoutParams(-1, -1))
        changed()
    }
    internal fun detach(popup: HukoriToolPopup, layer: View) {
        if (layer.parent === root) root.removeView(layer)
    }
    internal fun released(popup: HukoriToolPopup) { entries.remove(popup); changed() }
    fun dismissTop(): Boolean = entries.lastOrNull()?.let { it.dismissFromUser(); true } ?: false
    val isEmpty: Boolean get() = entries.isEmpty()
    override fun close() {
        closed = true
        var failure: Throwable? = null
        entries.toList().asReversed().forEach { popup ->
            try { popup.dismiss() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
}

/** Original PopupWindow content/anchoring without an Activity-owned secondary window. */
class HukoriToolPopup(
    private val owner: HukoriToolOverlays,
    val contentView: View,
    private val requestedWidth: Int,
    private val requestedHeight: Int,
    private val focusable: Boolean,
) : AutoCloseable {
    var isOutsideTouchable = true
    var isTouchable = true
    var elevation: Float
        get() = contentView.elevation
        set(value) { contentView.elevation = value }
    var isShowing = false
        private set
    private var dismissed: (() -> Unit)? = null
    private var dismissRequested: (() -> Unit)? = null
    private var interceptUserDismiss: (() -> Boolean)? = null
    private var showAttempted = false
    private var closing = false
    private var anchor: View? = null
    private var xOffset = 0
    private var yOffset = 0
    private var bottomSheet = false
    private var centered = false
    private var centerMargin = 0
    private var sheetFraction = 0.9f
    private var previousFocus: View? = null
    private val layer = object : FrameLayout(contentView.context) {
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP && isOutsideTouchable) dismissFromUser()
            return true
        }
        override fun dispatchTouchEvent(event: MotionEvent): Boolean = if (!isTouchable) true else super.dispatchTouchEvent(event)
    }.apply {
        isFocusable = this@HukoriToolPopup.focusable
        isFocusableInTouchMode = this@HukoriToolPopup.focusable
        clipChildren = false
        clipToPadding = false
        setOnKeyListener { _, code, event ->
            if (code == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) { dismissFromUser(); true } else false
        }
    }
    private val layout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> position() }
    fun setBackgroundDrawable(background: Drawable?) { layer.background = background }
    fun setOnDismissListener(listener: () -> Unit) { dismissed = listener }
    fun setOnDismissRequestedListener(listener: () -> Unit) { dismissRequested = listener }
    fun setUserDismissInterceptor(interceptor: () -> Boolean) { interceptUserDismiss = interceptor }
    fun dismissFromUser() { if (!closing && interceptUserDismiss?.invoke() == true) return; dismiss() }
    fun showAsDropDown(anchor: View, x: Int, y: Int) {
        check(!showAttempted)
        this.anchor = anchor; xOffset = x; yOffset = y
        show()
    }
    fun showBottomSheet(fraction: Float = 0.9f) {
        check(!showAttempted && fraction in 0.1f..1f)
        bottomSheet = true; sheetFraction = fraction
        layer.setBackgroundColor(0x52000000)
        show()
        contentView.post {
            if (isShowing) {
                contentView.translationY = contentView.height.toFloat()
                contentView.animate().translationY(0f).setDuration(240).start()
            }
        }
    }
    /** Material picker/dialog content within the same authenticated window and UI thread. */
    fun showCentered(dimAmount: Float = 0.32f, marginDp: Int = 16) {
        check(!showAttempted && dimAmount in 0f..1f && marginDp in 0..64)
        centered = true
        centerMargin = (marginDp * contentView.resources.displayMetrics.density).toInt()
        layer.setBackgroundColor((dimAmount * 255).toInt() shl 24)
        show()
    }
    private fun show() {
        check(contentView.parent == null) { "工具面板已由其他窗口持有" }
        showAttempted = true
        previousFocus = owner.root.findFocus()
        try {
            // Own the entire partial initialization, including a child attach failure.
            // A failed cleanup must remain reachable from the session's retirement.
            owner.retain(this)
            layer.addView(contentView, FrameLayout.LayoutParams(requestedWidth, requestedHeight, Gravity.TOP or Gravity.LEFT))
            owner.attach(this, layer)
            isShowing = true
            owner.root.addOnLayoutChangeListener(layout)
            ViewCompat.setOnApplyWindowInsetsListener(layer) { _, insets -> position(); insets }
            position()
            if (focusable) layer.requestFocus()
            ViewCompat.requestApplyInsets(layer)
        } catch (error: Throwable) {
            try { dismiss() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        }
    }
    private fun position() {
        if (!isShowing || closing) return
        val root = owner.root
        if (root.width <= 0 || root.height <= 0) return
        val insets = ViewCompat.getRootWindowInsets(root)
        val safe = insets?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val keyboard = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
        val left = (safe?.left ?: 0) + centerMargin
        val top = (safe?.top ?: 0) + centerMargin
        val availableWidth = (root.width - left - (safe?.right ?: 0) - centerMargin).coerceAtLeast(1)
        val bottom = root.height - maxOf(keyboard, safe?.bottom ?: 0) - centerMargin
        val availableHeight = (bottom - top).coerceAtLeast(1)
        val width = if (bottomSheet || requestedWidth == ViewGroup.LayoutParams.MATCH_PARENT) availableWidth else requestedWidth
        val height = when {
            bottomSheet -> (availableHeight * sheetFraction).toInt().coerceAtLeast(1)
            requestedHeight == ViewGroup.LayoutParams.MATCH_PARENT -> availableHeight
            else -> requestedHeight
        }
        contentView.measure(
            View.MeasureSpec.makeMeasureSpec(if (width >= 0) width.coerceAtMost(availableWidth) else availableWidth,
                if (width >= 0) View.MeasureSpec.EXACTLY else View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(if (height >= 0) height.coerceAtMost(availableHeight) else availableHeight,
                if (height >= 0) View.MeasureSpec.EXACTLY else View.MeasureSpec.AT_MOST),
        )
        val x: Int; val y: Int
        if (bottomSheet) { x = left; y = bottom - contentView.measuredHeight }
        else if (centered) {
            x = left + (availableWidth - contentView.measuredWidth) / 2
            y = top + (availableHeight - contentView.measuredHeight) / 2
        }
        else {
            val location = IntArray(2); val base = IntArray(2)
            val target = anchor ?: return
            target.getLocationOnScreen(location); root.getLocationOnScreen(base)
            x = (location[0] - base[0] + xOffset).coerceIn(left, maxOf(left, left + availableWidth - contentView.measuredWidth))
            y = (location[1] - base[1] + target.height + yOffset).coerceIn(top, maxOf(top, bottom - contentView.measuredHeight))
        }
        val params = contentView.layoutParams as FrameLayout.LayoutParams
        if (params.width != contentView.measuredWidth || params.height != contentView.measuredHeight || params.leftMargin != x || params.topMargin != y) {
            params.width = contentView.measuredWidth; params.height = contentView.measuredHeight
            params.leftMargin = x; params.topMargin = y
            contentView.layoutParams = params
        }
    }
    fun dismiss() {
        if (!showAttempted) return
        closing = true
        isTouchable = false
        val cleanup = com.hewei.hukori.screentools.lifecycle.HukoriCleanup()
        cleanup.attempt { dismissRequested?.invoke(); dismissRequested = null }
        // Clear focus while its old owner is still attached. Callers close their draft
        // before this so an IME composition callback cannot commit to an ended editor.
        cleanup.attempt { contentView.clearFocus() }
        cleanup.attempt { contentView.animate().cancel() }
        cleanup.attempt { owner.detach(this, layer); isShowing = false }
        cleanup.attempt { owner.root.removeOnLayoutChangeListener(layout) }
        cleanup.attempt { ViewCompat.setOnApplyWindowInsetsListener(layer, null) }
        cleanup.attempt { if (contentView.parent === layer) layer.removeView(contentView) }
        cleanup.finish()
        owner.released(this)
        showAttempted = false
        interceptUserDismiss = null
        anchor = null
        val focus = previousFocus; previousFocus = null
        if (focus?.isAttachedToWindow == true) focus.requestFocus()
        val callback = dismissed; dismissed = null
        callback?.invoke()
    }
    override fun close() = dismiss()
}
