package com.hewei.hukori.screentools.utils

import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.ColorUtils
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

/** GestureEVO fixed card edge/shadow, with an explicit owner for all view listeners. */
internal object HukoriGlassChrome {
    fun create(card: MaterialCardView, blurRadius: Float = 28f * card.resources.displayMetrics.density) = Owner(card,blurRadius)
    class Owner(private val card: MaterialCardView, private val blurRadius: Float) : AutoCloseable {
        private var closed = false
        private var started = false
        private var failed = false
        private val parent = card.parent as? ViewGroup
        private val shadow = SoftGlassShadowView(card.context, blurRadius)
        private val bounds = RectF()
        private val listener = ViewTreeObserver.OnPreDrawListener { safely { place() }; true }
        private val attach = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) = safely { view.viewTreeObserver.addOnPreDrawListener(listener) }
            override fun onViewDetachedFromWindow(view: View) = safely {
                if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnPreDrawListener(listener)
            }
        }
        private fun safely(block: () -> Unit) {
            if (closed || failed) return
            try { block() } catch (error: Throwable) {
                failed = true
                android.util.Log.e("HukoriScreenTools","Glass chrome stopped",error)
                try { close() } catch (cleanup: Throwable) { android.util.Log.e("HukoriScreenTools","Glass chrome still owned",cleanup) }
            }
        }
        /** The caller retains this owner before any view/listener is attached. */
        fun start() {
        check(!started && !closed); started = true
        val density = card.resources.displayMetrics.density
        card.strokeWidth = density.toInt().coerceAtLeast(1)
        card.strokeColor = ColorUtils.setAlphaComponent(MaterialColors.getColor(card,
            com.google.android.material.R.attr.colorOnSurface), 20)
        val parent = parent ?: return
        parent.clipChildren = false; parent.clipToPadding = false
        parent.addView(shadow, parent.indexOfChild(card),
            if (parent is ConstraintLayout) ConstraintLayout.LayoutParams(0, 0) else ViewGroup.MarginLayoutParams(0, 0))
        card.addOnAttachStateChangeListener(attach)
        if (card.isAttachedToWindow) card.viewTreeObserver.addOnPreDrawListener(listener)
        place()
        }
        private fun place() {
            shadow.visibility = card.visibility
            if (card.visibility != View.VISIBLE) return
            val w = card.width.coerceAtLeast(card.measuredWidth)
            val h = card.height.coerceAtLeast(card.measuredHeight)
            if (w <= 0 || h <= 0) return
            bounds.set(0f, 0f, w.toFloat(), h.toFloat())
            shadow.cornerRadius = if (card.radius > 0f) card.radius else card.shapeAppearanceModel.topLeftCornerSize.getCornerSize(bounds)
            val blur = shadow.blurRadius
            val left = (card.x - blur).toInt(); val top = (card.y - blur).toInt()
            val width = (w + 2 * blur).toInt(); val height = (h + 2 * blur).toInt()
            if (shadow.alpha != card.alpha) shadow.alpha = card.alpha
            if (shadow.left != left || shadow.top != top || shadow.width != width || shadow.height != height)
                shadow.layout(left, top, left + width, top + height)
        }
        override fun close() {
            closed = true
            val cleanup = com.hewei.hukori.screentools.lifecycle.HukoriCleanup()
            cleanup.attempt { card.removeOnAttachStateChangeListener(attach) }
            cleanup.attempt { if (card.viewTreeObserver.isAlive) card.viewTreeObserver.removeOnPreDrawListener(listener) }
            cleanup.attempt { if (parent != null && shadow.parent === parent) parent.removeView(shadow) }
            cleanup.finish()
        }
    }
}
