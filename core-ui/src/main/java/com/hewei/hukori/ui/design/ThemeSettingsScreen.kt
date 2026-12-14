package com.hewei.hukori.ui.design

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.glass.HukoriBlurredBar
import com.hewei.hukori.ui.design.glass.LocalBarBackdrop
import com.hewei.hukori.ui.design.glass.rememberHukoriBackdrop
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.glass.GlassDialogDefaults
import top.yukonga.miuix.kmp.glass.glassDialogSurface
import top.yukonga.miuix.kmp.layout.DialogDefaults
import top.yukonga.miuix.kmp.layout.DialogMotion
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.Colors
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import kotlin.math.roundToInt

@Composable
fun ThemeSettingsScreen(
    settings: AppearancePreferences,
    onBack: () -> Unit,
    update: ((AppearancePreferences) -> AppearancePreferences) -> Unit,
    error: String? = null,
    preview: ((AppearancePreferences) -> AppearancePreferences) -> Unit = update,
    commandTabIcon: ImageVector = AppSymbols.Play,
) {
    val mode = parseThemeModeOrDefault(settings.themeMode)
    val systemDark = isSystemInDarkTheme()
    val isSystem = mode == HukoriThemeMode.SYSTEM || mode == HukoriThemeMode.MONET_SYSTEM
    val useMonet = mode.supportsAccentColor
    val isDark = when (mode) {
        HukoriThemeMode.LIGHT, HukoriThemeMode.MONET_LIGHT -> false
        HukoriThemeMode.DARK, HukoriThemeMode.MONET_DARK -> true
        else -> systemDark
    }
    fun resolveThemeMode(system: Boolean, dark: Boolean, monet: Boolean): HukoriThemeMode = when {
        system && monet -> HukoriThemeMode.MONET_SYSTEM
        system -> HukoriThemeMode.SYSTEM
        dark && monet -> HukoriThemeMode.MONET_DARK
        dark -> HukoriThemeMode.DARK
        monet -> HukoriThemeMode.MONET_LIGHT
        else -> HukoriThemeMode.LIGHT
    }

    val backdrop = rememberHukoriBackdrop()
    val scrollBehavior = MiuixScrollBehavior()
    val onOverscroll: (Float) -> Unit = remember(scrollBehavior.state) { { scrollBehavior.state.overscrollOffset = it } }
    val wide = rememberIsWideScreen()
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    val advancedDisclosure = rememberHukoriDisclosureState(showAdvanced, HukoriDisclosureScene.FormSection)
    val accents = remember(settings.accentColorHex) {
        if (HukoriAccentColorPresets.any { it.hex.orEmpty().equals(settings.accentColorHex, true) }) HukoriAccentColorPresets
        else HukoriAccentColorPresets + HukoriAccentColorPreset("自定义（${settings.accentColorHex}）", settings.accentColorHex)
    }
    val accentIndex = accents.indexOfFirst { it.hex.orEmpty().equals(settings.accentColorHex, true) }.coerceAtLeast(0)
    val supportsBottomBarWidth = settings.bottomBar.style == BottomBarStyle.LIQUID || settings.bottomBar.style == BottomBarStyle.FLOATING
    val lowGlassContrast = when (settings.bottomBar.style) {
        BottomBarStyle.LIQUID -> (settings.bottomBar.glass.blurRadiusDp ?: 20) < 6 && (settings.bottomBar.glass.tintPercent ?: 100) < 35
        BottomBarStyle.IOS_LIQUID -> settings.bottomBar.effectiveIosGlass.blurRadiusDp < 6 && settings.bottomBar.effectiveIosGlass.opacityPercent < 40
        else -> false
    }

    Scaffold(
        contentWindowInsets = pageContentInsets,
        topBar = {
            HukoriBlurredBar(backdrop) { active ->
                AdaptiveTopAppBar(
                    title = "主题设置",
                    scrollBehavior = scrollBehavior,
                    color = if (active) Color.Transparent else MiuixTheme.colorScheme.background,
                    navigationIcon = {
                        BackNavigationIcon(onClick = onBack, modifier = Modifier.testTag("theme_back"))
                    },
                )
            }
        },
        containerColor = MiuixTheme.colorScheme.background,
        modifier = Modifier.semantics { testTagsAsResourceId = true },
    ) { padding ->
        CompositionLocalProvider(LocalBarBackdrop provides backdrop) {
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .then(if (settings.samplesBackdrop) backdrop?.captureModifier ?: Modifier else Modifier)
                    .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal)),
            ) {
                val side = if (wide) ((maxWidth - 800.dp) / 2).coerceAtLeast(0.dp) else 0.dp
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = side)
                        .scrollEndHaptic()
                        .overScrollVertical(onOffsetChanged = onOverscroll)
                        .nestedScroll(scrollBehavior.nestedScrollConnection)
                        .testTag("theme_settings"),
                    overscrollEffect = null,
                    contentPadding = PaddingValues(
                        top = padding.calculateTopPadding() + 8.dp,
                        bottom = padding.calculateBottomPadding() + pageBottomInset + 24.dp,
                    ),
                ) {
                    item(key = "themePreview") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp)
                                .padding(bottom = 12.dp)
                                .selectableGroup(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ThemeModePreview(
                                title = "浅色",
                                settings = settings,
                                useMonet = useMonet,
                                dark = false,
                                wide = wide,
                                isSelected = !isSystem && !isDark,
                                onClick = {
                                    val next = resolveThemeMode(system = false, dark = false, monet = useMonet)
                                    update { it.copy(themeMode = next.name) }
                                },
                                modifier = Modifier.weight(1f).testTag("theme_preview_light"),
                            )
                            ThemeModePreview(
                                title = "深色",
                                settings = settings,
                                useMonet = useMonet,
                                dark = true,
                                wide = wide,
                                isSelected = !isSystem && isDark,
                                onClick = {
                                    val next = resolveThemeMode(system = false, dark = true, monet = useMonet)
                                    update { it.copy(themeMode = next.name) }
                                },
                                modifier = Modifier.weight(1f).testTag("theme_preview_dark"),
                            )
                        }
                    }

                    groupedCardItems(
                        keyPrefix = "theme_follow_system",
                        items = listOf(
                            CardItem("follow_system") {
                                SwitchPreference(
                                    title = "跟随系统",
                                    summary = if (isSystem) "当前随系统自动切换（${if (systemDark) "深色" else "浅色"}）" else "当前已手动固定为${if (isDark) "深色" else "浅色"}",
                                    checked = isSystem,
                                    onCheckedChange = { follow ->
                                        update { current ->
                                            val currentMode = parseThemeModeOrDefault(current.themeMode)
                                            val currentMonet = currentMode.supportsAccentColor
                                            val currentDark = when (currentMode) {
                                                HukoriThemeMode.LIGHT, HukoriThemeMode.MONET_LIGHT -> false
                                                HukoriThemeMode.DARK, HukoriThemeMode.MONET_DARK -> true
                                                else -> systemDark
                                            }
                                            val next = resolveThemeMode(system = follow, dark = currentDark, monet = currentMonet)
                                            current.copy(themeMode = next.name)
                                        }
                                    },
                                    modifier = Modifier.testTag("theme_follow_system"),
                                )
                            },
                        ),
                    )

                    item(key = "heading_color") { SmallTitle("主题配色") }
                    groupedCardItems(
                        keyPrefix = "theme_color",
                        items = buildList {
                            add(CardItem("monet") {
                                SwitchPreference(
                                    title = "Monet 取色",
                                    checked = useMonet,
                                    onCheckedChange = { enabled ->
                                        update { current ->
                                            val currentMode = parseThemeModeOrDefault(current.themeMode)
                                            val currentSystem = currentMode == HukoriThemeMode.SYSTEM || currentMode == HukoriThemeMode.MONET_SYSTEM
                                            val currentDark = when (currentMode) {
                                                HukoriThemeMode.LIGHT, HukoriThemeMode.MONET_LIGHT -> false
                                                HukoriThemeMode.DARK, HukoriThemeMode.MONET_DARK -> true
                                                else -> systemDark
                                            }
                                            val next = resolveThemeMode(system = currentSystem, dark = currentDark, monet = enabled)
                                            current.copy(themeMode = next.name)
                                        }
                                    },
                                    modifier = Modifier.testTag("theme_mode"),
                                )
                                HukoriReveal(
                                    visible = useMonet,
                                    scene = HukoriDisclosureScene.DependentField,
                                ) {
                                    Column(Modifier.padding(bottom = 12.dp)) {
                                        ThemeChoice("主题色", null, accents.map { it.label }, accentIndex, "theme_accent") { index ->
                                            update { it.copy(accentColorHex = accents[index].hex.orEmpty()) }
                                        }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState())
                                                .padding(horizontal = 16.dp, vertical = 6.dp),
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            accents.forEachIndexed { index, preset ->
                                                val chosen = index == accentIndex
                                                val swatch = parseHexColorOrNull(preset.hex) ?: HukoriBrandSeed
                                                Box(
                                                    modifier = Modifier
                                                        .size(32.dp)
                                                        .clip(CircleShape)
                                                        .background(if (preset.hex == null) MiuixTheme.colorScheme.secondaryContainer else swatch)
                                                        .then(
                                                            if (chosen) Modifier.border(2.5.dp, MiuixTheme.colorScheme.onSurface, CircleShape)
                                                            else Modifier.border(1.dp, MiuixTheme.colorScheme.outline.copy(alpha = 0.35f), CircleShape),
                                                        )
                                                        .clickable { update { it.copy(accentColorHex = preset.hex.orEmpty()) } },
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    if (preset.hex == null) {
                                                        Icon(
                                                            imageVector = if (chosen) AppSymbols.Ok else AppSymbols.Theme,
                                                            contentDescription = preset.label,
                                                            modifier = Modifier.size(16.dp),
                                                            tint = MiuixTheme.colorScheme.onSecondaryContainer,
                                                        )
                                                    } else if (chosen) {
                                                        Icon(
                                                            imageVector = AppSymbols.Ok,
                                                            contentDescription = preset.label,
                                                            modifier = Modifier.size(16.dp),
                                                            tint = if (swatch.luminance() > 0.55f) Color.Black else Color.White,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            })
                            if (isDark || isSystem) {
                                add(CardItem("pure_black") {
                                    ThemeToggle(
                                        title = "纯黑背景",
                                        summary = if (isDark) "深色模式下使用纯黑背景" else "深色模式下使用纯黑背景（跟随系统深色时生效）",
                                        checked = settings.pureBlack,
                                        tag = "theme_pure_black",
                                    ) { value ->
                                        update { it.copy(pureBlack = value) }
                                    }
                                })
                            }
                        },
                    )

                    item(key = "heading_appearance_bar") { SmallTitle("外观与底栏") }
                    item(key = "bottom_preview_card") {
                        BottomBarPreviewSection(
                            settings = settings,
                            wide = wide,
                            previewTag = "theme_bottom_preview",
                            commandTabIcon = commandTabIcon,
                            modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 12.dp),
                        )
                    }

                    groupedCardItems(
                        keyPrefix = "theme_core_bar",
                        items = buildList {
                            add(CardItem("ui_appearance") {
                                ThemeChoice("界面外观", null, UiAppearance.entries.map { it.label },
                                    settings.uiAppearance.ordinal, "theme_appearance") { index ->
                                    val chosen = UiAppearance.entries[index]
                                    update {
                                        it.copy(
                                            uiAppearance = chosen,
                                            menuAppearance = AppearanceOverride.FOLLOW,
                                            bottomBarAppearance = AppearanceOverride.FOLLOW,
                                        )
                                    }
                                }
                            })
                            add(CardItem("bottom_style") {
                                ThemeChoice("底栏样式", null, BottomBarStyle.entries.map { it.label }, settings.bottomBar.style.ordinal,
                                    "bottom_style_setting") { index ->
                                    update {
                                        it.copy(
                                            bottomBar = it.bottomBar.copy(style = BottomBarStyle.entries[index]),
                                            lastFloatingStyle = BottomBarStyle.entries[index].takeUnless { style -> style == BottomBarStyle.STANDARD } ?: it.lastFloatingStyle,
                                        )
                                    }
                                }
                            })
                            add(CardItem("bottom_labels") {
                                ThemeChoice("文字标签", null, BottomBarLabels.entries.map { it.label }, settings.bottomBar.labels.ordinal, "bottom_labels_setting") { index ->
                                    update { it.copy(bottomBar = it.bottomBar.copy(labels = BottomBarLabels.entries[index])) }
                                }
                            })
                            if (supportsBottomBarWidth) {
                                add(CardItem("bottom_width") {
                                    ThemeChoice("底栏宽度", null, BottomBarWidth.entries.map { it.label },
                                        settings.bottomBar.width.ordinal, "bottom_width_setting") { index ->
                                        update { it.copy(bottomBar = it.bottomBar.copy(width = BottomBarWidth.entries[index])) }
                                    }
                                    HukoriReveal(
                                        visible = settings.bottomBar.width == BottomBarWidth.CUSTOM,
                                        scene = HukoriDisclosureScene.DependentField,
                                    ) {
                                        IntegerSliderPreference("可用宽度", settings.bottomBar.widthPercent, 40..100, "%", "bottom_width_percent",
                                            preview = { value -> preview { it.copy(bottomBar = it.bottomBar.copy(widthPercent = value)) } }) { value ->
                                            update { it.copy(bottomBar = it.bottomBar.copy(widthPercent = value)) }
                                        }
                                    }
                                })
                            }
                            add(CardItem("scale_slider") {
                                IntegerSliderPreference("界面缩放", settings.scalePercent, 80..110, "%", "theme_scale_slider",
                                    keyPoints = listOf(80f, 90f, 100f, 110f),
                                    preview = { value -> preview { it.copy(scalePercent = value) } }) { value ->
                                    update { it.copy(scalePercent = value) }
                                }
                            })
                        },
                    )

                    item(key = "advanced_appearance_header") {
                        Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable { showAdvanced = !showAdvanced }
                                    .padding(horizontal = 16.dp)
                                    .testTag("theme_advanced_toggle"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "高级外观调校",
                                    style = MiuixTheme.textStyles.headline2,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MiuixTheme.colorScheme.onSurface,
                                )
                                Icon(
                                    imageVector = AppSymbols.ExpandMore,
                                    contentDescription = if (showAdvanced) "收起高级外观调校" else "展开高级外观调校",
                                    modifier = Modifier
                                        .size(20.dp)
                                        .graphicsLayer { rotationZ = 180f * advancedDisclosure.progress },
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                                )
                            }
                            HukoriReveal(advancedDisclosure) {
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    if (useMonet) {
                                        Card(Modifier.fillMaxWidth()) {
                                            ThemeChoice("色彩算法", null, PaletteStyle.entries.map { it.label },
                                                settings.paletteStyle.ordinal, "theme_palette") { index ->
                                                update { it.copy(paletteStyle = PaletteStyle.entries[index]) }
                                            }
                                            HukoriFormSwap(settings.paletteStyle == PaletteStyle.CMF) { cmf ->
                                                if (cmf) {
                                                    BasicComponent(title = "色彩规范", summary = "CMF 固定 2026 规范")
                                                } else {
                                                    ThemeChoice("色彩规范", null, ColorSpecification.entries.map { it.label },
                                                        settings.colorSpec.ordinal, "theme_color_spec") { index ->
                                                        update { it.copy(colorSpec = ColorSpecification.entries[index]) }
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    Card(Modifier.fillMaxWidth()) {
                                        ThemeChoice("菜单外观覆盖", null, AppearanceOverride.entries.map { it.label },
                                            settings.menuAppearance.ordinal, "theme_menu_appearance") { index ->
                                            update { it.copy(menuAppearance = AppearanceOverride.entries[index]) }
                                        }
                                        ThemeChoice("底栏外观覆盖", null, AppearanceOverride.entries.map { it.label },
                                            settings.bottomBarAppearance.ordinal, "bottom_appearance_setting") { index ->
                                            update { it.copy(bottomBarAppearance = AppearanceOverride.entries[index]) }
                                        }
                                        ThemeToggle("玻璃效果", "关闭后使用实色背景", settings.glassEffectsEnabled,
                                            "theme_glass_effects", Build.VERSION.SDK_INT >= 33) { value ->
                                            update { it.copy(glassEffectsEnabled = value) }
                                        }
                                        if (!settings.usesGlass) {
                                            ThemeToggle("普通界面模糊", "顶栏与传统底栏表面模糊", settings.blurEnabled,
                                                "theme_blur", Build.VERSION.SDK_INT >= 33) { value ->
                                                update { it.copy(blurEnabled = value) }
                                            }
                                        }
                                        HukoriReveal(
                                            visible = settings.samplesBackdrop && Build.VERSION.SDK_INT >= 33,
                                            scene = HukoriDisclosureScene.DependentField,
                                        ) {
                                            ThemeChoice(if (settings.usesGlass) "顶栏背景" else "顶栏模糊样式", null,
                                                if (settings.usesGlass) listOf("渐变背景", "渐进模糊") else TopBarBlurStyle.entries.map { it.label },
                                                settings.topBarBlurStyle.ordinal, "theme_blur_style") { index ->
                                                update { it.copy(topBarBlurStyle = TopBarBlurStyle.entries[index]) }
                                            }
                                        }
                                        if (Build.VERSION.SDK_INT < 33) {
                                            Text(
                                                text = "当前系统低于 Android 13，实时玻璃与模糊自动回退为实色背景",
                                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                                style = MiuixTheme.textStyles.footnote1,
                                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                            )
                                        }
                                    }

                                    val opticsActive = settings.bottomBarUsesGlass && settings.glassEffectsEnabled &&
                                        (settings.bottomBar.style == BottomBarStyle.LIQUID || settings.bottomBar.style == BottomBarStyle.IOS_LIQUID) &&
                                        Build.VERSION.SDK_INT >= 33
                                    if (opticsActive) {
                                        BottomBarPreviewSection(
                                            settings = settings,
                                            wide = false,
                                            previewTag = "theme_bottom_optics_preview",
                                        )
                                    }
                                    Card(Modifier.fillMaxWidth()) {
                                        HukoriReveal(
                                            visible = settings.bottomBarUsesGlass && settings.glassEffectsEnabled && settings.bottomBar.style == BottomBarStyle.LIQUID && Build.VERSION.SDK_INT >= 33,
                                            scene = HukoriDisclosureScene.DependentField,
                                        ) {
                                            Column {
                                                val glass = settings.bottomBar.glass
                                                IntegerSliderPreference("模糊半径", glass.blurRadiusDp ?: 20, 0..100, "dp", "glass_blur_radius",
                                                    preview = { value -> preview { it.copy(bottomBar = it.bottomBar.copy(glass = it.bottomBar.glass.copy(blurRadiusDp = value))) } }) { value ->
                                                    update { it.copy(bottomBar = it.bottomBar.copy(glass = it.bottomBar.glass.copy(blurRadiusDp = value))) }
                                                }
                                                IntegerSliderPreference("折射范围", glass.edgeWidthPercent ?: 100, 25..200, "%", "glass_edge_width",
                                                    preview = { value -> preview { it.copy(bottomBar = it.bottomBar.copy(glass = it.bottomBar.glass.copy(edgeWidthPercent = value))) } }) { value ->
                                                    update { it.copy(bottomBar = it.bottomBar.copy(glass = it.bottomBar.glass.copy(edgeWidthPercent = value))) }
                                                }
                                                IntegerSliderPreference("折射强度", glass.refractionPercent ?: 100, 0..200, "%", "glass_refraction",
                                                    preview = { value -> preview { it.copy(bottomBar = it.bottomBar.copy(glass = it.bottomBar.glass.copy(refractionPercent = value))) } }) { value ->
                                                    update { it.copy(bottomBar = it.bottomBar.copy(glass = it.bottomBar.glass.copy(refractionPercent = value))) }
                                                }
                                                IntegerSliderPreference("底色强度", glass.tintPercent ?: 100, 0..200, "%", "glass_tint",
                                                    preview = { value -> preview { it.copy(bottomBar = it.bottomBar.copy(glass = it.bottomBar.glass.copy(tintPercent = value))) } }) { value ->
                                                    update { it.copy(bottomBar = it.bottomBar.copy(glass = it.bottomBar.glass.copy(tintPercent = value))) }
                                                }
                                                ArrowPreference(title = "恢复默认玻璃参数", modifier = Modifier.testTag("glass_reset"), onClick = {
                                                    update { it.copy(bottomBar = it.bottomBar.copy(glass = GlassPreferences())) }
                                                })
                                            }
                                        }
                                        HukoriReveal(
                                            visible = settings.bottomBarUsesGlass && settings.glassEffectsEnabled && settings.bottomBar.style == BottomBarStyle.IOS_LIQUID && Build.VERSION.SDK_INT >= 33,
                                            scene = HukoriDisclosureScene.DependentField,
                                        ) {
                                            Column {
                                                val optics = settings.bottomBar.effectiveIosGlass
                                                fun change(transform: (IosGlassPreferences) -> IosGlassPreferences): (AppearancePreferences) -> AppearancePreferences =
                                                    { value -> value.copy(bottomBar = value.bottomBar.copy(iosGlass = transform(value.bottomBar.effectiveIosGlass))) }
                                                IntegerSliderPreference("模糊半径", optics.blurRadiusDp, 0..100, "dp", "ios_glass_blur",
                                                    preview = { v -> preview(change { it.copy(blurRadiusDp = v) }) }) { v -> update(change { it.copy(blurRadiusDp = v) }) }
                                                IntegerSliderPreference("折射范围", optics.lensRadiusDp, 0..50, "dp", "ios_glass_edge",
                                                    preview = { v -> preview(change { it.copy(lensRadiusDp = v) }) }) { v -> update(change { it.copy(lensRadiusDp = v) }) }
                                                IntegerSliderPreference("折射强度", optics.refractionDp, 0..50, "dp", "ios_glass_refraction",
                                                    preview = { v -> preview(change { it.copy(refractionDp = v) }) }) { v -> update(change { it.copy(refractionDp = v) }) }
                                                IntegerSliderPreference("底色强度", optics.opacityPercent, 0..100, "%", "ios_glass_tint",
                                                    preview = { v -> preview(change { it.copy(opacityPercent = v) }) }) { v -> update(change { it.copy(opacityPercent = v) }) }
                                                ArrowPreference(title = "恢复默认 iOS 玻璃参数", modifier = Modifier.testTag("ios_glass_reset"), onClick = {
                                                    update(change { IosGlassPreferences() })
                                                })
                                            }
                                        }
                                        if (lowGlassContrast && settings.bottomBarUsesGlass && settings.glassEffectsEnabled && Build.VERSION.SDK_INT >= 33) {
                                            Text(
                                                text = "当前模糊与底色均较低，已自动应用可读性底线以防标签难以辨认",
                                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                                style = MiuixTheme.textStyles.footnote1,
                                                color = MiuixTheme.colorScheme.error,
                                            )
                                        }
                                        ArrowPreference(title = "恢复底栏默认设置", modifier = Modifier.testTag("bottom_reset"), onClick = {
                                            update { it.copy(bottomBar = BottomBarPreferences(), lastFloatingStyle = BottomBarStyle.LIQUID) }
                                        })
                                    }

                                    Card(Modifier.fillMaxWidth()) {
                                        ThemeChoice("页面切换手势", "纵向滚动时是否允许跨轴横向切页", MainPagerGesture.entries.map { it.label },
                                            settings.pagerGesture.ordinal, "pager_gesture_setting") { index ->
                                            update { it.copy(pagerGesture = MainPagerGesture.entries[index]) }
                                        }
                                        ThemeToggle(
                                            title = "预测性返回手势",
                                            summary = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) "系统级返回缩放预览（Android 14+）" else "需 Android 14 及以上系统支持",
                                            checked = settings.predictiveBack,
                                            tag = "theme_predictive_back",
                                            enabled = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE,
                                        ) { value ->
                                            update { it.copy(predictiveBack = value) }
                                        }
                                        ThemeToggle(
                                            title = "横移返回手势",
                                            summary = "在应用内从屏幕左侧右滑返回上一页",
                                            checked = settings.swipeBack,
                                            tag = "theme_swipe_back",
                                        ) { value ->
                                            update { it.copy(swipeBack = value) }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (error != null) {
                        item(key = "theme_error") {
                            Text(error, Modifier.padding(horizontal = 20.dp, vertical = 12.dp), color = MiuixTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BottomBarPreviewSection(
    settings: AppearancePreferences,
    wide: Boolean,
    previewTag: String,
    commandTabIcon: ImageVector = AppSymbols.Play,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Card(
            Modifier.fillMaxWidth(),
            insideMargin = PaddingValues(0.dp),
        ) {
            Box(Modifier.fillMaxWidth().height(168.dp).background(MiuixTheme.colorScheme.surfaceContainer)) {
                val previewBackdrop = rememberHukoriBackdrop()
                Column(Modifier.fillMaxSize().then(previewBackdrop?.captureModifier ?: Modifier).padding(20.dp)) {
                    Text("应弦", style = MiuixTheme.textStyles.headline2)
                    Text("有所触动，自有响应。", color = MiuixTheme.colorScheme.primary)
                    Spacer(Modifier.height(12.dp + pageBottomInset))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        repeat(5) { Box(Modifier.size(36.dp).background(MiuixTheme.colorScheme.primary.copy(alpha = .15f + it * .15f))) }
                    }
                }
                var selected by remember { mutableIntStateOf(0) }
                // Use the production bar, consuming the device inset only in this embedded preview.
                Box(Modifier.align(Alignment.BottomCenter).consumeWindowInsets(WindowInsets.navigationBars)) {
                    HukoriBottomBar(
                        listOf(
                            HukoriNavigationItem("一键指令", commandTabIcon),
                            HukoriNavigationItem("自动指令", AppSymbols.ControlCenter),
                            HukoriNavigationItem("创意工坊", AppSymbols.CloudFill),
                            HukoriNavigationItem("设置", AppSymbols.AppSettings),
                        ),
                        selected,
                        { selected = it },
                        settings.bottomBar,
                        previewBackdrop,
                        Modifier.testTag(previewTag),
                    )
                }
            }
        }
        if (wide) {
            Text(
                text = "当前为宽屏侧边栏模式，底栏设置仅在窄屏 / 竖屏时生效",
                modifier = Modifier.padding(horizontal = 6.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun ThemeModePreview(
    title: String,
    settings: AppearancePreferences,
    useMonet: Boolean,
    dark: Boolean,
    wide: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val monetColors = if (useMonet || (dark && settings.pureBlack)) {
        val previewMode = when {
            useMonet && dark -> HukoriThemeMode.MONET_DARK
            useMonet -> HukoriThemeMode.MONET_LIGHT
            dark -> HukoriThemeMode.DARK
            else -> HukoriThemeMode.LIGHT
        }
        val accent = parseHexColorOrNull(settings.accentColorHex)
        val controller = remember(context, previewMode, accent, settings.paletteStyle, settings.colorSpec, dark) {
            createHukoriThemeController(context, previewMode, accent, settings, dark)
        }
        val base = controller.currentColors()
        if (dark && settings.pureBlack) base.copy(background = Color.Black, surface = Color.Black) else base
    } else {
        null
    }

    Card(
        modifier = modifier.semantics(mergeDescendants = true) {
            role = Role.RadioButton
            selected = isSelected
        },
        cornerRadius = 26.dp,
        insideMargin = PaddingValues(vertical = 6.dp),
        colors = CardDefaults.defaultColors(color = Color.Transparent),
        onClick = onClick,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .squircleBorder(
                    width = 3.dp,
                    color = if (isSelected) MiuixTheme.colorScheme.primary else Color.Transparent,
                    cornerRadius = 26.dp,
                )
                .padding(6.dp),
        ) {
            ThemeModeIllustration(dark = dark, wide = wide, monetColors = monetColors)
        }
        Text(
            text = title,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            color = if (isSelected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceSecondary,
            style = MiuixTheme.textStyles.body2,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun ThemeModeIllustration(
    dark: Boolean,
    wide: Boolean,
    monetColors: Colors?,
    modifier: Modifier = Modifier,
) {
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .aspectRatio(if (wide) 2f else 1f)
            .squircleClip(20.dp),
    ) {
        if (monetColors != null) {
            drawRect(color = monetColors.background)
        } else {
            drawRect(brush = Brush.verticalGradient(listOf(Color(0xFF406EFF), Color(0xFF55B9FA))))
        }
        val illustrationWidth = size.width * if (wide) 0.7f else 1f
        val start = (size.width - illustrationWidth) / 2f
        val unitX = illustrationWidth / 680f
        val unitY = size.height / 680f
        val cornerUnit = minOf(unitX, unitY)
        val panelColor = if (dark) Color.Black.copy(alpha = 0.2f) else Color.White.copy(alpha = 0.2f)
        val lineColor = if (dark) Color.White.copy(alpha = 0.35f) else Color(0xFF285ABC).copy(alpha = 0.6f)
        for (index in 0..1) {
            val top = 148f + 208f * index
            val containerColor = when {
                monetColors == null -> panelColor
                index == 0 -> monetColors.secondaryContainerVariant
                else -> monetColors.surfaceContainer
            }
            val contentColor = when {
                monetColors == null -> lineColor
                index == 0 -> monetColors.onSecondaryContainerVariant
                else -> monetColors.onSurfaceContainer
            }
            drawRoundRect(
                color = containerColor,
                topLeft = Offset(start + 48f * unitX, top * unitY),
                size = Size(584f * unitX, 176f * unitY),
                cornerRadius = CornerRadius(44f * cornerUnit),
            )
            for ((offset, width) in listOf(52f to 460f, 100f to 312f)) {
                drawRoundRect(
                    color = contentColor,
                    topLeft = Offset(start + 112f * unitX, (top + offset) * unitY),
                    size = Size(width * unitX, 24f * unitY),
                    cornerRadius = CornerRadius(12f * cornerUnit),
                )
            }
        }
    }
}

@Composable
private fun ThemeChoice(title: String, summary: String?, choices: List<String>, selected: Int, tag: String, select: (Int) -> Unit) {
    HukoriDropdownPreference(
        title = title,
        summary = summary,
        items = choices,
        selectedIndex = selected,
        onSelectedIndexChange = select,
        modifier = Modifier.testTag(tag),
    )
}

@Composable
private fun ThemeToggle(title: String, summary: String?, checked: Boolean, tag: String, enabled: Boolean = true, change: (Boolean) -> Unit) {
    val active by rememberUpdatedState(enabled && LocalHukoriContentActive.current)
    val latest by rememberUpdatedState(change)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    SwitchPreference(
        title = title,
        summary = summary,
        checked = checked,
        onCheckedChange = { if (alive && active) latest(it) },
        enabled = enabled,
        modifier = Modifier.testTag(tag),
    )
}

/** Preview is synchronous; persistence happens once at release, cancellation, navigation or manual confirmation. */
@Composable
fun IntegerSliderPreference(
    title: String,
    value: Int,
    range: IntRange,
    unit: String,
    tag: String,
    keyPoints: List<Float>? = if (range.count() <= 7) range.map(Int::toFloat) else null,
    preview: (Int) -> Unit = {},
    save: (Int) -> Unit,
) {
    var draft by remember { mutableFloatStateOf(value.toFloat()) }
    var pending by remember { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var gestureDensity by remember { mutableStateOf<Density?>(null) }
    val density = LocalDensity.current
    val currentPreview by rememberUpdatedState(preview)
    val currentSave by rememberUpdatedState(save)
    val finish by rememberUpdatedState<() -> Unit>({
        if (pending) {
            pending = false
            currentSave(draft.roundToInt().coerceIn(range))
        }
    })
    LaunchedEffect(value) { if (!pending) draft = value.toFloat() }
    DisposableEffect(Unit) { onDispose { finish() } }
    // Keep the active control's density stable when global UI scale changes under the finger.
    CompositionLocalProvider(LocalDensity provides (gestureDensity ?: density)) {
        ArrowPreference(
            title = title,
            modifier = Modifier.testTag("${tag}_setting"),
            holdDownState = editing,
            onClick = { editing = true },
            endActions = { Text("${draft.roundToInt()}$unit", color = MiuixTheme.colorScheme.onSurfaceVariantSummary) },
            bottomAction = {
                Slider(
                    draft,
                    { next ->
                        draft = if (range.count() <= 7) next.roundToInt().toFloat() else next
                        pending = true
                        currentPreview(draft.roundToInt().coerceIn(range))
                    },
                    modifier = Modifier
                        .testTag(tag)
                        .semantics {
                            setProgress { target ->
                                draft = target.coerceIn(range.first.toFloat(), range.last.toFloat())
                                pending = true
                                currentPreview(draft.roundToInt())
                                finish()
                                true
                            }
                        }
                        .pointerInput(Unit) {
                            try {
                                awaitPointerEventScope {
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        if (event.changes.any { it.pressed } && gestureDensity == null) gestureDensity = density
                                        val after = awaitPointerEvent(PointerEventPass.Final)
                                        if (after.changes.none { it.pressed }) {
                                            finish()
                                            gestureDensity = null
                                        }
                                    }
                                }
                            } finally {
                                finish()
                                gestureDensity = null
                            }
                        },
                    valueRange = range.first.toFloat()..range.last.toFloat(),
                    onValueChangeFinished = { finish() },
                    keyPoints = keyPoints,
                    showKeyPoints = keyPoints != null,
                    magnetThreshold = if (range.count() <= 7) .5f / (range.last - range.first) else .01f,
                )
            },
        )
    }
    IntegerPreferenceDialog(
        editing,
        title,
        draft.roundToInt(),
        range,
        unit,
        tag,
        onDismiss = { editing = false },
        onConfirm = {
            draft = it.toFloat()
            currentPreview(it)
            currentSave(it)
            pending = false
            editing = false
        },
    )
}

@Composable
private fun IntegerPreferenceDialog(
    show: Boolean,
    title: String,
    value: Int,
    range: IntRange,
    unit: String,
    tag: String,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    var text by rememberSaveable { mutableStateOf(value.toString()) }
    LaunchedEffect(show) { if (show) text = value.toString() }
    val action = rememberPopupAction(show)
    val currentAction by rememberUpdatedState(action)
    val active by rememberUpdatedState(show && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun cancel() {
        if (active && alive && currentAction === action) action.execute(onDismiss)
    }
    val parsed = text.trim().toIntOrNull()?.takeIf { it in range }
    val glass = rememberPopupGlass(show)
    val compact = isCompactHukoriDialogWindow()
    OverlayDialog(motion = if (glass) DialogMotion.Glass else DialogMotion.Default,
        surface = if (glass) glassDialogSurface(glassBackdrop(LocalOverlayBackdrop.current), stroke = glassStroke(GlassDialogDefaults.stroke())) else null,
        show = show,
        onDismissRequest = ::cancel,
        onDismissFinished = action::finish,
        outsideMargin = if (compact) DpSize(DialogDefaults.outsideMargin.width, HukoriCompactDialogMargin) else DialogDefaults.outsideMargin,
        insideMargin = if (compact) DpSize(DialogDefaults.insideMargin.width, 0.dp) else DialogDefaults.insideMargin,
    ) {
        CompositionLocalProvider(
            LocalHukoriGlassInputSurface provides glass,
            LocalHukoriContentActive provides (active && !action.pending),
        ) {
            HukoriDialogBody(
                modifier = Modifier.hukoriContentInteraction(active && !action.pending),
                verticalContentPadding = if (compact) HukoriCompactDialogMargin else 0.dp,
                actions = {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        HukoriDialogButton("取消", ::cancel, modifier = Modifier.weight(1f).testTag("${tag}_cancel"))
                        HukoriDialogButton(
                            "确定",
                            onClick = {
                                if (active && alive && currentAction === action) {
                                    parsed?.let { number -> if (action.execute { onConfirm(number) }) onDismiss() }
                                }
                            },
                            enabled = parsed != null && !action.pending,
                            modifier = Modifier.weight(1f).testTag("${tag}_confirm"),
                            primary = true,
                        )
                    }
                },
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        title,
                        Modifier.fillMaxWidth(),
                        fontSize = MiuixTheme.textStyles.title4.fontSize,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center,
                        color = DialogDefaults.titleColor(),
                    )
                    Text(
                        "${range.first}$unit - ${range.last}$unit",
                        Modifier.fillMaxWidth(),
                        textAlign = TextAlign.Center,
                        color = DialogDefaults.summaryColor(),
                    )
                    HukoriTextField(
                        text,
                        { text = it },
                        modifier = Modifier.fillMaxWidth().testTag("${tag}_input"),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        trailingIcon = {
                            Text(unit, Modifier.padding(end = 16.dp), color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                        },
                    )
                    if (text.isNotBlank() && parsed == null) {
                        Text(
                            text = "请输入 ${range.first}$unit 至 ${range.last}$unit 之间的整数",
                            modifier = Modifier.fillMaxWidth().testTag("${tag}_error"),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.error,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}
