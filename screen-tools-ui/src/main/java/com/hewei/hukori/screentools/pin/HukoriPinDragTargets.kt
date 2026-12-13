package com.hewei.hukori.screentools.pin

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.os.Build
import android.view.DragEvent
import android.view.Gravity
import android.view.LayoutInflater
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import com.google.android.material.R as MaterialR
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.hewei.hukori.screentools.R
import com.hewei.hukori.screentools.databinding.HukoriToolsPinDragTargetsBinding
import kotlin.math.roundToInt

internal class HukoriPinDragTargets(
    private val host: HukoriPinHost,
    position: String,
    onCancel: () -> Unit = {},
    onRepin: (() -> Unit)? = null,
    onEnded: (accepted: Boolean) -> Unit,
) : AutoCloseable {
    private val context = host.context
    private val palette = com.hewei.hukori.screentools.ui.HukoriToolPalette(context)
    private var closed = false
    private val title = "HukoriPinDragTargets"
    private val binding = HukoriToolsPinDragTargetsBinding.inflate(
        LayoutInflater.from(context)
    )
    private var highlighted: MaterialCardView? = null
    private val actionPreview = com.hewei.hukori.screentools.drop.HukoriDragActionPreview(
        windows = host.windows,
        position = position,
        insetSource = binding.root,
        title = "$title:Preview",
    )

    // Left and right match the physical screen edges named in the setting.
    @SuppressLint("RtlHardcoded")
    private val params = WindowManager.LayoutParams().apply {
        host.windows.configure(this,
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            width = WindowManager.LayoutParams.WRAP_CONTENT,
            height = WindowManager.LayoutParams.WRAP_CONTENT,
            gravity = when (position) {
                "left" -> Gravity.LEFT or Gravity.CENTER_VERTICAL
                "right" -> Gravity.RIGHT or Gravity.CENTER_VERTICAL
                else -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            },
            allowDisplayCutout = false,
            title = this@HukoriPinDragTargets.title,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            setFitInsetsTypes(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            setFitInsetsIgnoringVisibility(true)
        }
    }

    init {
        val sidebar = position == "left" || position == "right"
        binding.tools.orientation = if (sidebar) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        binding.cancelIcon.isVisible = sidebar
        binding.cancelLabel.isVisible = !sidebar
        binding.pinIcon.isVisible = sidebar
        binding.pinLabel.isVisible = !sidebar
        binding.pinTarget.isVisible = onRepin != null
        binding.pinTarget.updateLayoutParams<LinearLayout.LayoutParams> {
            val gap = (4 * context.resources.displayMetrics.density).roundToInt()
            if (sidebar) topMargin = gap else marginStart = gap
        }
        bindTarget(binding.cancelTarget, R.drawable.hukori_tools_baseline_clear_24, onCancel, onEnded)
        if (onRepin != null) bindTarget(binding.pinTarget, R.drawable.hukori_tools_baseline_push_pin_24, onRepin)
    }

    fun show(): Boolean {
        check(!closed)
        refreshTheme()
        host.windows.add(binding.root, params)
        actionPreview.attach()
        return true
    }

    override fun close() {
        closed = true
        highlighted = null
        binding.cancelTarget.setOnDragListener(null)
        binding.pinTarget.setOnDragListener(null)
        val cleanup = com.hewei.hukori.screentools.lifecycle.HukoriCleanup()
        cleanup.attempt { actionPreview.close() }
        cleanup.attempt { host.windows.remove(binding.root) }
        cleanup.finish()
    }

    fun refreshTheme() {
        val onSurface = palette.onSurfaceColor.takeIf { it != 0 }
            ?: MaterialColors.getColor(binding.panel, MaterialR.attr.colorOnSurface)
        val surface = palette.surfaceContainerColor.takeIf { it != 0 }
            ?: MaterialColors.getColor(binding.panel, MaterialR.attr.colorSurfaceContainer)
        binding.panel.setCardBackgroundColor(surface)
        binding.panel.strokeColor = ColorUtils.setAlphaComponent(onSurface, 48)
        binding.cancelLabel.setTextColor(onSurface)
        binding.pinLabel.setTextColor(onSurface)
        val iconTint = ColorStateList.valueOf(onSurface)
        binding.cancelIcon.imageTintList = iconTint
        binding.pinIcon.imageTintList = iconTint
        styleDropTarget(binding.cancelTarget, highlighted === binding.cancelTarget)
        styleDropTarget(binding.pinTarget, highlighted === binding.pinTarget)
    }

    private fun styleDropTarget(card: MaterialCardView, active: Boolean) {
        card.strokeWidth = ((if (active) 2 else 1) * context.resources.displayMetrics.density).roundToInt().coerceAtLeast(1)
        card.strokeColor = if (active) palette.primaryColor else ColorUtils.setAlphaComponent(palette.onSurfaceColor, 28)
        card.setCardBackgroundColor(if (active) palette.secondaryContainerColor else palette.surfaceContainerHighColor)
    }

    private fun bindTarget(
        card: MaterialCardView,
        icon: Int,
        onDrop: () -> Unit,
        onEnded: (Boolean) -> Unit = {},
    ) {
        card.setOnDragListener { _, event ->
            if (closed || !host.windows.owns(binding.root)) return@setOnDragListener false
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED, DragEvent.ACTION_DRAG_LOCATION -> true
                DragEvent.ACTION_DRAG_ENTERED -> {
                    highlighted = card
                    styleDropTarget(card, true)
                    actionPreview.updatePosition()
                    actionPreview.show { it.setImageWithBackplate(icon) }
                    true
                }
                DragEvent.ACTION_DRAG_EXITED, DragEvent.ACTION_DROP, DragEvent.ACTION_DRAG_ENDED -> {
                    if (highlighted === card) {
                        highlighted = null
                        styleDropTarget(card, false)
                        actionPreview.hide()
                    }
                    when (event.action) {
                        DragEvent.ACTION_DROP -> onDrop()
                        DragEvent.ACTION_DRAG_ENDED -> onEnded(event.result)
                    }
                    true
                }
                else -> false
            }
        }
    }
}
