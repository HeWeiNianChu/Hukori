package com.hewei.hukori.model

// Persisted names remain stable. LIQUID was the Miuix renderer in beta01–beta03.
enum class BottomBarStyle(val label: String) {
    LIQUID("Miuix Glass"), FLOATING("普通悬浮"), STANDARD("传统底栏"), IOS_LIQUID("iOS 液态玻璃")
}
enum class BottomBarLabels(val label: String) { ALL("全部显示"), SELECTED("仅选中"), NONE("仅图标") }
enum class BottomBarWidth(val label: String) { IOS("iOS 预设"), MIUIX("Miuix 预设"), CUSTOM("自定义") }

@kotlinx.serialization.Serializable
data class IosGlassPreferences(
    val blurRadiusDp: Int = 14,
    val lensRadiusDp: Int = 24,
    val refractionDp: Int = 24,
    val opacityPercent: Int = 70,
) {
    fun normalized() = copy(blurRadiusDp = blurRadiusDp.coerceIn(0, 100),
        lensRadiusDp = lensRadiusDp.coerceIn(0, 50), refractionDp = refractionDp.coerceIn(0, 50),
        opacityPercent = opacityPercent.coerceIn(0, 100))
}

@kotlinx.serialization.Serializable
data class BottomBarPreferences(
    val style: BottomBarStyle = BottomBarStyle.LIQUID,
    val labels: BottomBarLabels = BottomBarLabels.ALL,
    // Retain old wire fields. Only iOS optics may migrate them, once; never Miuix glass.
    val blurRadius: Int = 14,
    val lensRadius: Int = 24,
    val opacity: Int = 70,
    val refractionAmount: Int? = null,
    val glass: GlassPreferences = GlassPreferences(),
    val iosGlass: IosGlassPreferences? = null,
    val width: BottomBarWidth = BottomBarWidth.IOS,
    val widthPercent: Int = 85,
) {
    val effectiveRefractionAmount: Int get() = refractionAmount ?: lensRadius
    val effectiveIosGlass: IosGlassPreferences get() = iosGlass ?: IosGlassPreferences(
        blurRadius, lensRadius, effectiveRefractionAmount, opacity).normalized()

    /** Called once at loading and before persistence; repeated normalization is idempotent. */
    fun normalized() = copy(glass = glass.normalized(), iosGlass = effectiveIosGlass.normalized(),
        widthPercent = widthPercent.coerceIn(40, 100), blurRadius = blurRadius.coerceIn(0, 100),
        lensRadius = lensRadius.coerceIn(0, 50), opacity = opacity.coerceIn(0, 100),
        refractionAmount = refractionAmount?.coerceIn(0, 50))

    /** Available width excludes safe horizontal insets. Presets are independent of renderer. */
    fun horizontalInsetDp(availableDp: Float, itemCount: Int): Float {
        val available = availableDp.coerceAtLeast(0f)
        val preferred = when (width) {
            BottomBarWidth.IOS -> if (labels == BottomBarLabels.NONE) 60f else 44f
            BottomBarWidth.MIUIX -> 24f
            BottomBarWidth.CUSTOM -> available * (100 - widthPercent.coerceIn(40, 100)) / 200f
        }
        // Native Glass reserves 8dp per side and 5dp on each item edge. A 58dp
        // slot fits 48dp semantics, but its outer 48dp touch corners fall outside
        // the 54dp capsule clip (radius27, cornerY3). A 62dp slot also fits those
        // real pointer targets. All renderers share this bound to preserve width.
        val minimum = 62f * itemCount.coerceAtLeast(1) + 16f
        return preferred.coerceAtMost(((available - minimum) / 2f).coerceAtLeast(0f))
    }
}
