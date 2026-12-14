package com.hewei.hukori.ui.design

import android.os.Build
import com.hewei.hukori.ui.design.glass.LocalHukoriBlurAvailable
import com.hewei.hukori.ui.design.glass.observeHukoriBlurAvailability
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.hewei.hukori.model.AppearancePreferences
import com.hewei.hukori.model.PaletteStyle
import com.hewei.hukori.model.ColorSpecification
import androidx.compose.ui.graphics.Color
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController
import top.yukonga.miuix.kmp.theme.ThemePaletteStyle
import top.yukonga.miuix.kmp.theme.ThemeColorSpec

val LocalAppearance = staticCompositionLocalOf { AppearancePreferences() }

/** Fallback seed used on pre-Android-12 devices when Monet is enabled without a custom accent. */
val HukoriBrandSeed = Color(0xFF2196F3)

enum class HukoriThemeMode(
    val label: String,
    val colorSchemeMode: ColorSchemeMode,
    val supportsAccentColor: Boolean,
) {
    SYSTEM("跟随系统", ColorSchemeMode.System, false),
    LIGHT("浅色", ColorSchemeMode.Light, false),
    DARK("深色", ColorSchemeMode.Dark, false),
    MONET_SYSTEM("Monet（跟随系统）", ColorSchemeMode.MonetSystem, true),
    MONET_LIGHT("Monet（浅色）", ColorSchemeMode.MonetLight, true),
    MONET_DARK("Monet（深色）", ColorSchemeMode.MonetDark, true),
}

data class HukoriAccentColorPreset(
    val label: String,
    val hex: String?,
)

val HukoriAccentColorPresets: List<HukoriAccentColorPreset> = listOf(
    HukoriAccentColorPreset(label = "系统取色", hex = null),
    HukoriAccentColorPreset("粉色", "#B94073"),
    HukoriAccentColorPreset("红色", "#BA1A1A"),
    HukoriAccentColorPreset("橙色", "#944A00"),
    HukoriAccentColorPreset("琥珀", "#8C5300"),
    HukoriAccentColorPreset("黄色", "#795900"),
    HukoriAccentColorPreset("黄绿", "#5E6400"),
    HukoriAccentColorPreset("绿色", "#006D39"),
    HukoriAccentColorPreset("青色", "#006A64"),
    HukoriAccentColorPreset("青绿", "#006874"),
    HukoriAccentColorPreset("浅蓝", "#00639B"),
    HukoriAccentColorPreset("蓝色", "#335BBC"),
    HukoriAccentColorPreset("靛青", "#5355A9"),
    HukoriAccentColorPreset("紫色", "#6750A4"),
    HukoriAccentColorPreset("深紫", "#7E42A4"),
    HukoriAccentColorPreset("灰蓝", "#575D7E"),
    HukoriAccentColorPreset("棕色", "#7D524A"),
)

@Composable
fun HukoriAppTheme(
    themeMode: HukoriThemeMode = HukoriThemeMode.MONET_SYSTEM,
    accentColor: Color? = null,
    appearance: AppearancePreferences = AppearancePreferences(),
    content: @Composable () -> Unit,
) {
    val systemDark = isSystemInDarkTheme()
    val dark = when (themeMode) {
        HukoriThemeMode.LIGHT, HukoriThemeMode.MONET_LIGHT -> false
        HukoriThemeMode.DARK, HukoriThemeMode.MONET_DARK -> true
        else -> systemDark
    }
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val systemSeed = remember(context, configuration, themeMode, accentColor, dark) {
        if (Build.VERSION.SDK_INT >= 31 && themeMode.supportsAccentColor && accentColor == null)
            systemThemeSeed(context, dark) else null
    }
    val controller = remember(themeMode, accentColor, systemSeed, appearance.paletteStyle, appearance.colorSpec, dark) {
        cachedHukoriThemeController(themeMode, accentColor ?: systemSeed, appearance, dark)
    }
    val density = LocalDensity.current
    val scaledDensity = remember(density, appearance.scalePercent) {
        Density(density.density * appearance.scalePercent.coerceIn(80, 110) / 100f, density.fontScale)
    }
    val blurAvailable = observeHukoriBlurAvailability()
    CompositionLocalProvider(LocalHukoriBlurAvailable provides blurAvailable, LocalPlatformDensity provides density, LocalDensity provides scaledDensity, LocalAppearance provides appearance) {
        MiuixTheme(controller = controller) {
            if (dark && appearance.pureBlack) {
                val base = MiuixTheme.colorScheme
                val pureColors = remember(base) {
                    base.copy(background = Color.Black, surface = Color.Black)
                }
                MiuixTheme(colors = pureColors, content = content)
            } else {
                content()
            }
        }
    }
}

private data class ThemeControllerKey(
    val mode: ColorSchemeMode,
    val accentValue: ULong?,
    val palette: ThemePaletteStyle,
    val spec: ThemeColorSpec,
    val dark: Boolean,
)

private val themeControllerCache = object : LinkedHashMap<ThemeControllerKey, ThemeController>(8, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ThemeControllerKey, ThemeController>?): Boolean = size > 8
}

private fun cachedHukoriThemeController(
    themeMode: HukoriThemeMode,
    resolvedAccent: Color?,
    appearance: AppearancePreferences,
    dark: Boolean,
): ThemeController {
    val effectiveAccent = if (themeMode.supportsAccentColor) resolvedAccent ?: HukoriBrandSeed else null
    val palette = when (appearance.paletteStyle) {
        PaletteStyle.TONAL_SPOT -> ThemePaletteStyle.TonalSpot
        PaletteStyle.NEUTRAL -> ThemePaletteStyle.Neutral
        PaletteStyle.VIBRANT -> ThemePaletteStyle.Vibrant
        PaletteStyle.EXPRESSIVE -> ThemePaletteStyle.Expressive
        PaletteStyle.RAINBOW -> ThemePaletteStyle.Rainbow
        PaletteStyle.FRUIT_SALAD -> ThemePaletteStyle.FruitSalad
        PaletteStyle.MONOCHROME -> ThemePaletteStyle.Monochrome
        PaletteStyle.FIDELITY -> ThemePaletteStyle.Fidelity
        PaletteStyle.CONTENT -> ThemePaletteStyle.Content
        PaletteStyle.CMF -> ThemePaletteStyle.Cmf
    }
    val spec = if (appearance.colorSpec == ColorSpecification.SPEC_2025 && appearance.paletteStyle.supports2025)
        ThemeColorSpec.Spec2025 else ThemeColorSpec.Spec2021
    val key = ThemeControllerKey(themeMode.colorSchemeMode, effectiveAccent?.value, palette, spec, dark)
    return synchronized(themeControllerCache) {
        themeControllerCache.getOrPut(key) {
            ThemeController(
                colorSchemeMode = themeMode.colorSchemeMode,
                keyColor = effectiveAccent,
                paletteStyle = palette,
                colorSpec = spec,
                isDark = dark,
            )
        }
    }
}

/** Shared with desktop widgets so a selected seed/style/spec has one source of truth. */
fun createHukoriThemeController(context: android.content.Context, themeMode: HukoriThemeMode,
    accentColor: Color?, appearance: AppearancePreferences, dark: Boolean): ThemeController {
    val seed = if (Build.VERSION.SDK_INT >= 31 && themeMode.supportsAccentColor && accentColor == null)
        systemThemeSeed(context, dark) else HukoriBrandSeed
    return cachedHukoriThemeController(themeMode, accentColor ?: seed, appearance, dark)
}

/** Parse "#RRGGBB" (with optional alpha) into a [Color], or null when malformed/blank. */
fun parseHexColorOrNull(hex: String?): Color? {
    if (hex.isNullOrBlank()) return null
    val raw = hex.trim().removePrefix("#")
    return try {
        when (raw.length) {
            6 -> Color(android.graphics.Color.parseColor("#$raw"))
            8 -> Color(android.graphics.Color.parseColor("#$raw"))
            else -> null
        }
    } catch (_: IllegalArgumentException) {
        null
    }
}

fun parseThemeModeOrDefault(name: String?): HukoriThemeMode {
    if (name.isNullOrBlank()) return HukoriThemeMode.MONET_SYSTEM
    return HukoriThemeMode.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
        ?: HukoriThemeMode.MONET_SYSTEM
}
