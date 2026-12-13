package com.hewei.hukori.screentools.utils

import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.RectF
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.graphics.ColorUtils
import androidx.annotation.RequiresApi
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors

internal class HukoriToolGlass : AutoCloseable {
    private val regions = HukoriCardBlur()
    private val shadows = java.util.IdentityHashMap<MaterialCardView,AutoCloseable>()
    private companion object {
        const val GLASS_CARD_ALPHA = 0.80f
        const val LIGHT_WINDOW_GLASS_WHITE_MIX = 0.65f
        const val LIGHT_WINDOW_GLASS_CARD_ALPHA = 0.78f
        const val LIGHT_OVERLAY_GLASS_WHITE_MIX = 0.28f
        const val OVERLAY_DUAL_GLASS_ALPHA = 0.88f
        const val GLASS_SCRIM_ALPHA = 0.32f
        const val GLASS_EDGE_ALPHA = 20
    }

    fun glassCardColor(color: Int, enabled: Boolean): Int {
        if (!enabled) return color
        return ColorUtils.setAlphaComponent(color, (GLASS_CARD_ALPHA * 255).toInt())
    }

    fun glassScrimColor(color: Int, enabled: Boolean): Int {
        if (!enabled) return color
        return ColorUtils.setAlphaComponent(color, (GLASS_SCRIM_ALPHA * 255).toInt())
    }

    /**
     * Card-region blur is only for the card switch on its own.
     * With background blur also on, the card is just made transparent.
     */
    fun usesCardRegionBlur(backgroundBlur: Boolean, cardBlur: Boolean): Boolean {
        return cardBlur && !backgroundBlur
    }

    fun applyCardStyle(
        card: MaterialCardView,
        color: Int,
        glassEnabled: Boolean,
        clearForeground: Boolean = false,
        blurRegion: Boolean = true,
        backgroundBlurEnabled: Boolean = false,
        overlayOnContent: Boolean = false,
        glassAlpha: Float? = null,
    ) {
        val effectiveGlass = glassEnabled && (backgroundBlurEnabled || regions.available)
        val isLightTheme = card.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        val dualGlass = effectiveGlass && backgroundBlurEnabled
        val targetColor = when {
            dualGlass && overlayOnContent && isLightTheme -> {
                ColorUtils.setAlphaComponent(
                    ColorUtils.blendARGB(color, Color.WHITE, LIGHT_OVERLAY_GLASS_WHITE_MIX),
                    (OVERLAY_DUAL_GLASS_ALPHA * 255).toInt()
                )
            }
            dualGlass && overlayOnContent -> {
                ColorUtils.setAlphaComponent(color, (OVERLAY_DUAL_GLASS_ALPHA * 255).toInt())
            }
            dualGlass && isLightTheme -> {
                ColorUtils.setAlphaComponent(
                    ColorUtils.blendARGB(color, Color.WHITE, LIGHT_WINDOW_GLASS_WHITE_MIX),
                    (LIGHT_WINDOW_GLASS_CARD_ALPHA * 255).toInt()
                )
            }
            effectiveGlass && glassAlpha != null -> {
                ColorUtils.setAlphaComponent(color, (glassAlpha * 255).toInt())
            }
            else -> glassCardColor(color, effectiveGlass)
        }
        // A new ColorStateList is not equal to the current one even when the color matches,
        // and setCardBackgroundColor invalidates the card on every result rebind.
        if (card.cardBackgroundColor?.defaultColor != targetColor) {
            card.setCardBackgroundColor(targetColor)
        }
        // Avoid the dark rim painted by system elevation; chrome is styled separately.
        if (card.cardElevation != 0f || card.elevation != 0f || card.translationZ != 0f) {
            card.cardElevation = 0f
            card.elevation = 0f
            card.translationZ = 0f
        }
        if (glassEnabled && clearForeground && card.foreground != null) card.foreground = null
        val available = regions.update(card, effectiveGlass && blurRegion) {
            card.setCardBackgroundColor(ColorUtils.setAlphaComponent(color,255))
        }
        if (!available && !backgroundBlurEnabled) card.setCardBackgroundColor(ColorUtils.setAlphaComponent(color,255))
    }

    fun applyGlassEdge(card: MaterialCardView, alpha: Int = GLASS_EDGE_ALPHA) {
        val strokeWidth = card.resources.displayMetrics.density.toInt().coerceAtLeast(1)
        val onSurface = MaterialColors.getColor(card, com.google.android.material.R.attr.colorOnSurface)
        val strokeColor = ColorUtils.setAlphaComponent(onSurface, alpha)
        if (card.strokeWidth != strokeWidth) card.strokeWidth = strokeWidth
        if (card.strokeColor != strokeColor) card.strokeColor = strokeColor
    }

    /** Subtle theme-colored edge plus a shadow behind the card. */
    fun applyFixedGlassChrome(card: MaterialCardView, blurRadius: Float = 28f * card.resources.displayMetrics.density) {
        applyGlassEdge(card)
        setCardShadowEnabled(card, true, blurRadius)
    }

    fun setCardShadowEnabled(card: MaterialCardView, enabled: Boolean,
                             blurRadius: Float = 28f * card.resources.displayMetrics.density) {
        if (enabled) {
            if (card !in shadows && card.parent is ViewGroup) {
                check(shadows.size < 64) { "玻璃阴影数量超过预算" }
                val owner = HukoriGlassChrome.create(card, blurRadius)
                shadows[card] = owner
                owner.start()
            }
        } else shadows[card]?.let { it.close(); shadows.remove(card) }
    }
    fun release(card: MaterialCardView) {
        val cleanup = com.hewei.hukori.screentools.lifecycle.HukoriCleanup()
        cleanup.attempt { regions.release(card) }
        cleanup.attempt { shadows[card]?.let { it.close(); shadows.remove(card) } }
        cleanup.finish()
    }
    override fun close() {
        val cleanup = com.hewei.hukori.screentools.lifecycle.HukoriCleanup()
        cleanup.attempt { regions.close() }
        shadows.keys.toList().forEach { card -> cleanup.attempt { shadows.getValue(card).close(); shadows.remove(card) } }
        cleanup.finish()
    }
}
