package com.hewei.hukori.model

enum class PaletteStyle(val label: String) {
    TONAL_SPOT("色调点（TonalSpot）"),
    NEUTRAL("中性（Neutral）"),
    VIBRANT("鲜明（Vibrant）"),
    EXPRESSIVE("表现力（Expressive）"),
    RAINBOW("彩虹（Rainbow）"),
    FRUIT_SALAD("水果沙拉（FruitSalad）"),
    MONOCHROME("单色（Monochrome）"),
    FIDELITY("保真（Fidelity）"),
    CONTENT("内容（Content）"),
    CMF("CMF（2026）");

    val supports2025: Boolean get() = when (this) {
        TONAL_SPOT, NEUTRAL, VIBRANT, EXPRESSIVE -> true
        else -> false
    }
}

enum class ColorSpecification(val label: String) { SPEC_2021("标准（2021）"), SPEC_2025("表现力（2025）") }

enum class TopBarBlurStyle(val label: String) { GAUSSIAN("高斯模糊"), PROGRESSIVE("渐进模糊") }

/** UI preferences are device-local; changing them never resets an account or a query. */
@kotlinx.serialization.Serializable
data class AppearancePreferences(
    val uiAppearance: UiAppearance = UiAppearance.GLASS,
    val glassEffectsEnabled: Boolean = true,
    val menuAppearance: AppearanceOverride = AppearanceOverride.FOLLOW,
    val bottomBarAppearance: AppearanceOverride = AppearanceOverride.FOLLOW,
    val pagerGesture: MainPagerGesture = MainPagerGesture.CROSS_AXIS,
    val themeMode: String = "SYSTEM",
    val pureBlack: Boolean = false,
    val accentColorHex: String = "",
    val paletteStyle: PaletteStyle = PaletteStyle.TONAL_SPOT,
    val colorSpec: ColorSpecification = ColorSpecification.SPEC_2025,
    val blurEnabled: Boolean = false,
    val topBarBlurStyle: TopBarBlurStyle = TopBarBlurStyle.GAUSSIAN,
    val predictiveBack: Boolean = true,
    val swipeBack: Boolean = true,
    val scalePercent: Int = 100,
    val bottomBar: BottomBarPreferences = BottomBarPreferences(),
    val lastFloatingStyle: BottomBarStyle = BottomBarStyle.LIQUID,
    val navigationRailExpanded: Boolean = false,
) {
    val usesGlass: Boolean get() = uiAppearance == UiAppearance.GLASS
    val menusUseGlass: Boolean get() = menuAppearance.resolve(uiAppearance) == UiAppearance.GLASS
    val bottomBarUsesGlass: Boolean get() = bottomBarAppearance.resolve(uiAppearance) == UiAppearance.GLASS &&
        bottomBar.style != BottomBarStyle.FLOATING && bottomBar.style != BottomBarStyle.STANDARD
    val samplesBackdrop: Boolean get() = (glassEffectsEnabled && (usesGlass || menusUseGlass || bottomBarUsesGlass)) ||
        (!usesGlass && blurEnabled)

    fun normalized(): AppearancePreferences = copy(
        scalePercent = scalePercent.coerceIn(80, 110),
        bottomBar = bottomBar.normalized(),
        lastFloatingStyle = lastFloatingStyle.takeUnless { it == BottomBarStyle.STANDARD } ?: BottomBarStyle.LIQUID,
    )

    fun withFloating(enabled: Boolean): AppearancePreferences = copy(
        lastFloatingStyle = bottomBar.style.takeUnless { it == BottomBarStyle.STANDARD } ?: lastFloatingStyle,
        bottomBar = bottomBar.copy(style = if (enabled) lastFloatingStyle else BottomBarStyle.STANDARD),
    )

    fun withLiquid(enabled: Boolean): AppearancePreferences {
        val style = if (enabled) BottomBarStyle.LIQUID else BottomBarStyle.FLOATING
        return copy(bottomBar = bottomBar.copy(style = style), lastFloatingStyle = style)
    }
}
