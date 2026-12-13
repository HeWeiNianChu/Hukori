package com.hewei.hukori.model

/** Presentation is independent of runtime shader support. */
enum class UiAppearance(val label: String) { GLASS("Glass"), ORDINARY("普通") }

/** A component can follow the application or choose its own presentation. */
enum class AppearanceOverride(val label: String) {
    FOLLOW("跟随全局"), GLASS("Glass"), ORDINARY("普通");
    fun resolve(global: UiAppearance): UiAppearance = when (this) {
        FOLLOW -> global
        GLASS -> UiAppearance.GLASS
        ORDINARY -> UiAppearance.ORDINARY
    }
}

enum class MainPagerGesture(val label: String) { CROSS_AXIS("CrossAxis"), NATIVE("Native") }

/** Null means use the current component's official light/dark recipe verbatim. */
@kotlinx.serialization.Serializable
data class GlassPreferences(
    val blurRadiusDp: Int? = null,
    val edgeWidthPercent: Int? = null,
    val refractionPercent: Int? = null,
    val tintPercent: Int? = null,
) {
    fun normalized() = copy(
        blurRadiusDp = blurRadiusDp?.coerceIn(0, 100),
        edgeWidthPercent = edgeWidthPercent?.coerceIn(25, 200),
        refractionPercent = refractionPercent?.coerceIn(0, 200),
        tintPercent = tintPercent?.coerceIn(0, 200),
    )
}
