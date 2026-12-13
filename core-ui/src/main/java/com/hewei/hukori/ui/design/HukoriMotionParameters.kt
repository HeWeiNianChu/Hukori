package com.hewei.hukori.ui.design

import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/** Scene names express the interaction, not the size of a particular screen. */
internal enum class HukoriMotionScene(val stiffness: Float) {
    // Sections need a visible unfolding phase, including after a costly first layout.
    // Keep compact field changes and panel navigation on their existing response.
    Field(900f), Section(220f), Panel(800f);

    fun sizeAnimationSpec(density: Float): SpringSpec<IntSize> {
        val threshold = (density * HukoriFoldMotion.HeightThresholdDp).roundToInt().coerceAtLeast(1)
        return spring(dampingRatio = 1f, stiffness = stiffness,
            visibilityThreshold = IntSize(threshold, threshold))
    }

    fun heightAnimationSpec(density: Float): SpringSpec<Float> =
        spring(dampingRatio = 1f, stiffness = stiffness,
            visibilityThreshold = density * HukoriFoldMotion.HeightThresholdDp)
}

object HukoriFoldMotion {
    const val ExitMillis = 80f
    const val EnterMillis = 120f
    const val HeightThresholdDp = 0.5f

    fun contentAlpha(visibleHeight: Float, lineHeight: Float): Float =
        (visibleHeight / lineHeight.coerceAtLeast(1f)).coerceIn(0f, 1f)
}
