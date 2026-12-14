// SPDX-License-Identifier: GPL-3.0-only
// Ported from GestureEVO. See screenshot-ui/PROVENANCE.md for upstream hashes and adaptations.
package com.hewei.hukori.screenshot.selection


data class GestureFluidConfig(
    val color: Int,
    val style: Style,
    val sizeScale: Float,
    val strokeWidthDp: Float,
    val strokeColor: Int,
) {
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
        get() = if (color != 0) color else 0xffe8def8.toInt()

    val resolvedStrokeColor: Int
        get() = if (strokeColor != 0) strokeColor else resolvedColor

    fun strokeWidthPx(density: Float): Float = strokeWidthDp * density

    fun baseRadiusPx(density: Float): Float = when (style) {
        Style.CLASSIC -> 80f
        Style.CAPSULE -> 64f
        Style.ARC -> 92f
    } * density * sizeScale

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

    fun maxTravelPx(density: Float): Float =
        HukoriFluidRippleView.MAX_BULGE_DISTANCE_DP * density * sizeScale

    companion object {
        val DEFAULT = GestureFluidConfig(
            color = 0,
            style = Style.CLASSIC,
            sizeScale = 1f,
            strokeWidthDp = 0f,
            strokeColor = 0,
        )
    }
}

