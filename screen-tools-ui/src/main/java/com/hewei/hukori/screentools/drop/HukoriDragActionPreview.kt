package com.hewei.hukori.screentools.drop

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.view.WindowInsetsCompat
import com.hewei.hukori.screentools.gesture.ui.RoundImageTextView

/** Shows the hovered drop action in a separate window so it does not participate in hit testing. */
internal class HukoriDragActionPreview(
    private val windows: com.hewei.hukori.screentools.ui.HukoriToolWindows,
    private val position: String,
    private val insetSource: View,
    title: String,
) : AutoCloseable {
    private val context = windows.context
    private val themedContext = context
    private val windowManager get() = windows.manager
    private var closed = false
    private val Number.dp2px: Float get() = toFloat() * context.resources.displayMetrics.density
    private val sidebar = position == "left" || position == "right"
    private val icon = RoundImageTextView(themedContext).apply {
        alpha = 0f
        setTransparentBackground(true)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val params = WindowManager.LayoutParams().apply {
        windows.configure(this,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            width = 100.dp2px.toInt(),
            height = 100.dp2px.toInt(),
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            allowDisplayCutout = sidebar,
            title = title,
        )
        if (sidebar) {
            flags = flags or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setFitInsetsTypes(0)
        }
    }

    fun attach() {
        check(!closed); updatePosition(); windows.add(icon, params)
    }

    override fun close() {
        closed = true
        icon.animate().cancel()
        icon.alpha = 0f
        windows.remove(icon)
    }

    fun show(bindIcon: (RoundImageTextView) -> Unit) {
        if (closed) return
        icon.animate().cancel()
        icon.setBadge(null)
        bindIcon(icon)
        icon.animate().alpha(1f).setDuration(FADE_MILLIS).start()
    }

    fun hide() {
        if (closed) return
        icon.animate().cancel()
        icon.animate().alpha(0f).setDuration(FADE_MILLIS).start()
    }

    @SuppressLint("RtlHardcoded")
    fun updatePosition() {
        if (sidebar) {
            val bounds = windows.dropSafeBounds(insetSource)
            val horizontalFraction = if (position == "left") 0.7f else 0.3f
            params.gravity = Gravity.TOP or Gravity.LEFT
            params.x = (bounds.left + bounds.width() * horizontalFraction - params.width / 2f)
                .toInt().coerceIn(bounds.left, (bounds.right - params.width).coerceAtLeast(bounds.left))
            params.y = (bounds.top + bounds.height() * 0.25f - params.height / 2f)
                .toInt().coerceIn(bounds.top, (bounds.bottom - params.height).coerceAtLeast(bounds.top))
        } else {
            params.y = windows.height / 3
        }
        if (!closed && windows.owns(icon)) windows.update(icon, params)
    }

    private companion object {
        const val FADE_MILLIS = 150L
    }
}

internal fun com.hewei.hukori.screentools.ui.HukoriToolWindows.dropSafeBounds(insetSource: View): Rect {
    val bounds: Rect
    val windowInsets: WindowInsetsCompat?
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val metrics = manager.currentWindowMetrics
        bounds = Rect(metrics.bounds)
        windowInsets = WindowInsetsCompat.toWindowInsetsCompat(metrics.windowInsets)
    } else {
        bounds = Rect(0, 0, width, height)
        windowInsets = insetSource.rootWindowInsets?.let {
            WindowInsetsCompat.toWindowInsetsCompat(it, insetSource)
        }
    }
    val insets = windowInsets?.getInsetsIgnoringVisibility(
        WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
    )
    if (insets != null) {
        bounds.left += insets.left
        bounds.top += insets.top
        bounds.right -= insets.right
        bounds.bottom -= insets.bottom
    }
    return bounds
}
