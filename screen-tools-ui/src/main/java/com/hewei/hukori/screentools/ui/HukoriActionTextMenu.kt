package com.hewei.hukori.screentools.ui

import androidx.core.graphics.drawable.toDrawable

import androidx.core.view.isGone

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

data class ActionTextMenuItem(
    val label: CharSequence,
    val destructive: Boolean = false,
    val icon: Drawable? = null,
    val onClick: () -> Unit
)

class ActionTextMenuCard(context: Context) : MaterialCardView(context) {
    private val Number.dp2px: Float get() = toFloat() * resources.displayMetrics.density
    private var palette = HukoriToolPalette(context)
    private val glass = com.hewei.hukori.screentools.utils.HukoriToolGlass()
    fun close() = glass.close()
    private val menuMinWidth = 70.dp2px.toInt()
    private var themedContext = context
    private var menuActions = emptyList<ActionTextMenuItem>()
    var cardBlurEnabled = false
    var backgroundBlurEnabled = false
    internal var emphasizeGlassSurface = false
    internal var showGlassShadow = true

    private val menuContainer = EqualWidthMenuContainer(context).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        minimumWidth = menuMinWidth
        setPadding(0, 4.dp2px.toInt(), 0, 4.dp2px.toInt())
    }

    init {
        radius = 12.dp2px
        cardElevation = 0f
        minimumWidth = menuMinWidth
        addView(menuContainer)
        refreshTheme()
    }

    fun setActions(actions: List<ActionTextMenuItem>, dismiss: () -> Unit) {
        menuActions = actions
        menuContainer.removeAllViews()
        actions.forEach { action ->
            menuContainer.addView(buildActionView(action, dismiss))
        }
        refreshTheme()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshTheme()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshTheme(newConfig)
    }

    fun refreshTheme(config: Configuration? = null) {
        val source = config?.let { context.createConfigurationContext(it) } ?: context
        themedContext = source
        palette = HukoriToolPalette(source)
        val isGlass = cardBlurEnabled || backgroundBlurEnabled
        val prominentGlass = isGlass && emphasizeGlassSurface
        val surface = if (prominentGlass) {
            palette.surfaceContainerHighestColor.takeIf { it != 0 }
                ?: resolveThemeColor(com.google.android.material.R.attr.colorSurfaceContainerHighest)
        } else {
            palette.surfaceContainerHighColor.takeIf { it != 0 }
                ?: resolveThemeColor(com.google.android.material.R.attr.colorSurfaceContainerHigh)
        }
        val onSurface = palette.onSurfaceColor.takeIf { it != 0 }
            ?: resolveThemeColor(com.google.android.material.R.attr.colorOnSurface)
        glass.applyCardStyle(
            card = this,
            color = surface,
            glassEnabled = isGlass,
            clearForeground = true,
            blurRegion = isGlass,
            backgroundBlurEnabled = false,
            overlayOnContent = true,
            glassAlpha = if (prominentGlass) 0.82f else null,
        )
        if (prominentGlass) {
            glass.applyGlassEdge(this, alpha = 64)
        } else {
            glass.applyGlassEdge(this)
        }
        glass.setCardShadowEnabled(this, showGlassShadow)
        menuActions.forEachIndexed { index, action ->
            val row = menuContainer.getChildAt(index) ?: return@forEachIndexed
            rowLabel(row)?.setTextColor(
                if (action.destructive) resolveThemeColor(androidx.appcompat.R.attr.colorError)
                else onSurface
            )
            row.background = ContextCompat.getDrawable(themedContext, resolveSelectableBackground())
        }
    }

    private fun resolveThemeColor(attr: Int): Int = MaterialColors.getColor(themedContext, attr, 0)

    private fun buildActionView(action: ActionTextMenuItem, dismiss: () -> Unit): View {
        val onSelect = View.OnClickListener {
            dismiss()
            action.onClick()
        }
        val icon = action.icon
        if (icon == null) {
            return TextView(themedContext).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    44.dp2px.toInt()
                )
                text = action.label
                gravity = Gravity.CENTER
                minWidth = menuMinWidth
                setPadding(16.dp2px.toInt(), 0, 16.dp2px.toInt(), 0)
                setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
                setSingleLine()
                setOnClickListener(onSelect)
            }
        }
        val label = TextView(themedContext).apply {
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f
            )
            text = action.label
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setSingleLine()
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        return LinearLayout(themedContext).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                44.dp2px.toInt()
            )
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumWidth = menuMinWidth
            setPadding(16.dp2px.toInt(), 0, 16.dp2px.toInt(), 0)
            addView(ImageView(themedContext).apply {
                layoutParams = LinearLayout.LayoutParams(20.dp2px.toInt(), 20.dp2px.toInt()).apply {
                    marginEnd = 10.dp2px.toInt()
                }
                setImageDrawable(icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
            })
            addView(label)
            setOnClickListener(onSelect)
        }
    }

    private fun rowLabel(row: View): TextView? {
        if (row is TextView) return row
        val group = row as? ViewGroup ?: return null
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child is TextView) return child
        }
        return null
    }

    private fun resolveSelectableBackground(): Int {
        val typedValue = TypedValue()
        themedContext.theme.resolveAttribute(
            android.R.attr.selectableItemBackground,
            typedValue,
            true
        )
        return typedValue.resourceId
    }

}

private class EqualWidthMenuContainer(context: Context) : LinearLayout(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)

        val availableChildWidth = measuredWidth - paddingLeft - paddingRight
        if (availableChildWidth <= 0) return

        var needsSecondPass = false
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.visibility != View.GONE && child.measuredWidth != availableChildWidth) {
                needsSecondPass = true
                break
            }
        }
        if (!needsSecondPass) return

        val childWidthSpec = MeasureSpec.makeMeasureSpec(availableChildWidth, MeasureSpec.EXACTLY)
        for (index in 0 until childCount) {
            val child = getChildAt(index)
            if (child.isGone) continue
            val childHeightSpec = MeasureSpec.makeMeasureSpec(child.measuredHeight, MeasureSpec.EXACTLY)
            child.measure(childWidthSpec, childHeightSpec)
        }
    }
}

class HukoriActionTextMenuPopup(
    private val context: Context,
    private val overlays: HukoriToolOverlays,
    private val minWidth: Int = (70 * context.resources.displayMetrics.density).toInt(),
    private val cardBlurEnabled: Boolean = false,
    private val backgroundBlurEnabled: Boolean = false,
) : AutoCloseable {
    private var popup: HukoriToolPopup? = null
    private var card: ActionTextMenuCard? = null
    private var focusObserver: ViewTreeObserver? = null
    private var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
    private var imeAtShow = Int.MIN_VALUE
    private var closing = false

    fun show(anchor: View, actions: List<ActionTextMenuItem>) {
        check(popup == null) { "Menu is already owned" }
        if (actions.isEmpty() || !anchor.isAttachedToWindow) return
        closing = false
        val view = ActionTextMenuCard(context).apply {
            cardBlurEnabled = this@HukoriActionTextMenuPopup.cardBlurEnabled
            backgroundBlurEnabled = this@HukoriActionTextMenuPopup.backgroundBlurEnabled
            isClickable = true
        }
        card = view
        view.setActions(actions.map { item -> item.copy(onClick = {
            if (!closing) { dismiss(); item.onClick() }
        }) }) {}
        view.measure(View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
        val width = view.measuredWidth.coerceAtLeast(minWidth)
        val height = view.measuredHeight
        val panel = HukoriToolPopup(overlays,view,width,height,false)
        popup = panel
        panel.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        panel.setOnDismissRequestedListener { closing = true; detachGuards(); view.close() }
        panel.setOnDismissListener { popup = null; card = null }
        val margin = (8 * context.resources.displayMetrics.density).toInt()
        view.alpha = 0.18f; view.scaleX = 0.95f; view.scaleY = 0.95f
        view.pivotX = (width - margin).toFloat(); view.pivotY = height / 2f
        try {
            panel.showAsDropDown(anchor,anchor.width-width,-anchor.height/2-height/2)
            view.refreshTheme()
            attachGuards(view)
            view.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start()
        } catch (error: Throwable) {
            try { close() } catch (cleanup: Throwable) { if (error !== cleanup) error.addSuppressed(cleanup) }
            throw error
        }
    }
    private fun attachGuards(view: View) {
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val next = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            if (imeAtShow == Int.MIN_VALUE) imeAtShow = next else if (!closing && next != imeAtShow) dismiss()
            insets
        }
        ViewCompat.setWindowInsetsAnimationCallback(view,object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
            override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                if (!closing && animation.typeMask and WindowInsetsCompat.Type.ime() != 0) dismiss()
            }
            override fun onProgress(insets: WindowInsetsCompat,runningAnimations: MutableList<WindowInsetsAnimationCompat>) = insets
        })
        val observer = view.viewTreeObserver
        val listener = ViewTreeObserver.OnWindowFocusChangeListener { if (!it && !closing) dismiss() }
        focusObserver = observer; focusListener = listener
        observer.addOnWindowFocusChangeListener(listener)
        ViewCompat.requestApplyInsets(view)
    }
    private fun detachGuards() {
        card?.let { ViewCompat.setOnApplyWindowInsetsListener(it,null); ViewCompat.setWindowInsetsAnimationCallback(it,null) }
        val observer = focusObserver; val listener = focusListener
        if (observer?.isAlive == true && listener != null) observer.removeOnWindowFocusChangeListener(listener)
        focusObserver = null; focusListener = null; imeAtShow = Int.MIN_VALUE
    }
    fun dismiss() {
        if (closing) return
        closing = true
        val panel = popup ?: return
        panel.isTouchable = false
        detachGuards()
        val view = card
        if (view?.isAttachedToWindow == true) {
            view.animate().cancel()
            view.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(150)
                .withEndAction { panel.dismiss() }.start()
        } else panel.dismiss()
    }
    override fun close() {
        closing = true
        detachGuards()
        card?.animate()?.cancel()
        popup?.dismiss()
        card?.close()
        popup = null; card = null
    }
}
