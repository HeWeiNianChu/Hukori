package com.hewei.hukori.screentools.gesture.ui

import android.content.Context

data class GestureFluidConfig(
    val density: Float,
    val fallbackColor: Int,
    val color: Int,
    val style: Style,
    val sizeScale: Float,
    val strokeWidthDp: Float,
    val strokeColor: Int,
) {
    private val Number.dp2px: Float get() = toFloat() * density
    enum class Style(val key: String) {
        CLASSIC("classic"),
        CAPSULE("capsule"),
        ARC("arc");

        companion object {
            fun fromKey(key: String): Style = when (key) {
                SHARP_LEGACY, CAPSULE.key -> CAPSULE
                WIDE_LEGACY, ARC.key -> ARC
                else -> CLASSIC
            }

            private const val SHARP_LEGACY = "sharp"
            private const val WIDE_LEGACY = "wide"
        }
    }

    val resolvedColor: Int
        get() = if (color != 0) color else fallbackColor

    val resolvedStrokeColor: Int
        get() = if (strokeColor != 0) strokeColor else resolvedColor

    val strokeWidthPx: Float
        get() = strokeWidthDp.dp2px

    val baseRadiusPx: Float
        get() = when (style) {
            Style.CLASSIC -> 80f
            Style.CAPSULE -> 64f
            Style.ARC -> 92f
        }.dp2px * sizeScale

    val peekFactor: Float
        get() = when (style) {
            Style.CLASSIC -> 0.6f
            Style.CAPSULE -> 0.5f
            Style.ARC -> 0.72f
        }

    val controlFactor: Float
        get() = when (style) {
            Style.CLASSIC -> 0.5f
            Style.CAPSULE -> 0.5f
            Style.ARC -> 0.5f
        }

    val maxTravelPx: Float
        get() = FluidRippleView.MAX_BULGE_DISTANCE_DP.dp2px * sizeScale

    companion object {
        fun defaults(context: Context) = GestureFluidConfig(
            density = context.resources.displayMetrics.density,
            fallbackColor = com.hewei.hukori.screentools.ui.HukoriToolPalette(context).secondaryContainerColor,
            color = 0,
            style = Style.CLASSIC,
            sizeScale = 1f,
            strokeWidthDp = 0f,
            strokeColor = 0,
        )
    }
}
