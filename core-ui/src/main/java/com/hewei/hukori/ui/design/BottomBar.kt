package com.hewei.hukori.ui.design

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.glass.HukoriBackdrop
import com.hewei.hukori.ui.design.glass.HukoriBlurredBar
import com.hewei.hukori.ui.design.glass.rememberHukoriBlurAvailable
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.glass.*
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme

data class HukoriNavigationItem(val label: String, val icon: ImageVector)

/** Only scroll content consumes this padding, so it can move behind a floating bar. */
val LocalFloatingBarInset = staticCompositionLocalOf { 0.dp }

@Composable
fun HukoriBottomBar(
    items: List<HukoriNavigationItem>, selectedIndex: Int, onSelected: (Int) -> Unit,
    settings: BottomBarPreferences, backdrop: HukoriBackdrop?, modifier: Modifier = Modifier,
    onReselect: ((Int) -> Unit)? = null,
) {
    if (items.isEmpty()) return
    val selected by rememberUpdatedState(selectedIndex)
    val onSelect by rememberUpdatedState(onSelected)
    val onReselectTab by rememberUpdatedState(onReselect)
    val select: (Int) -> Unit = { index ->
        if (index in items.indices) {
            if (index != selected) onSelect(index)
            else onReselectTab?.invoke(index)
        }
    }
    val appearance = LocalAppearance.current.copy(bottomBar = settings)
    val barModifier = modifier.semantics {
        testTagsAsResourceId = true
        contentDescription = if (settings.style == BottomBarStyle.STANDARD) "标准底栏" else if (appearance.bottomBarUsesGlass) "Glass 底栏" else "悬浮底栏"
    }
    val labelMode = when (settings.labels) {
        BottomBarLabels.ALL -> NavigationBarDisplayMode.IconAndText
        BottomBarLabels.SELECTED -> NavigationBarDisplayMode.IconWithSelectedLabel
        BottomBarLabels.NONE -> NavigationBarDisplayMode.IconOnly
    }
    if (settings.style == BottomBarStyle.STANDARD) {
        HukoriBlurredBar(backdrop, blurStyle = TopBarBlurStyle.GAUSSIAN) { blurActive ->
        NavigationBar(modifier = barModifier.testTag("bottom_navigation"), mode = labelMode,
            color = if (blurActive) Color.Transparent else MiuixTheme.colorScheme.surface) {
            items.forEachIndexed { index, tab ->
                NavigationBarItem(selected = selected == index, onClick = { select(index) },
                    icon = tab.icon, label = tab.label, modifier = Modifier.testTag("bottom_tab_$index"))
            }
        }
        }
        return
    }
    val barAppearance = appearance.copy(uiAppearance = if (appearance.bottomBarUsesGlass) UiAppearance.GLASS else UiAppearance.ORDINARY)
    CompositionLocalProvider(LocalAppearance provides barAppearance) {
        if (settings.style == BottomBarStyle.IOS_LIQUID) {
            com.hewei.hukori.ui.design.iosglass.liquid.IosLiquidGlassNavigationBar(
                items = items.map { NavigationItem(it.label, it.icon) }, selectedIndex = selected,
                onItemClick = select, backdrop = glassBackdrop(backdrop), isBlurActive = glassEffectsActive(),
                isDark = MiuixTheme.colorScheme.background.luminance() < .5f,
                showLabels = settings.labels != BottomBarLabels.NONE, settings = settings,
                modifier = barModifier.testTag("bottom_navigation"),
            )
        } else BoxWithConstraints(barModifier) {
            val inset = settings.horizontalInsetDp(maxWidth.value, items.size).dp
            Box(Modifier.padding(horizontal = inset).fillMaxWidth()) {
            if (appearance.bottomBarUsesGlass) GlassNavigationBar(
                items = items.mapIndexed { index, item ->
                    GlassNavigationItem(item.icon,
                        label = item.label.takeIf { settings.labels == BottomBarLabels.ALL ||
                            settings.labels == BottomBarLabels.SELECTED && index == selected },
                        contentDescription = item.label)
                },
                selectedIndex = selected, onSelect = select, backdrop = glassBackdrop(backdrop),
                modifier = Modifier.fillMaxWidth().testTag("bottom_navigation"),
                defaultWindowInsetsPadding = false,
                style = settings.glass.applyTo(GlassDefaults.Style),
                material = settings.glass.applyTo(GlassNavigationBarDefaults.material()),
                stroke = glassStroke(GlassNavigationBarDefaults.stroke()),
            ) else FloatingNavigationBar(
                modifier = Modifier.fillMaxWidth().testTag("bottom_navigation"),
                horizontalOutSidePadding = 0.dp, defaultWindowInsetsPadding = false,
            ) {
                CompositionLocalProvider(LocalNavigationBarDisplayMode provides labelMode) {
                Row(Modifier.fillMaxWidth()) {
                    items.forEachIndexed { index, item ->
                        NavigationBarItem(selected = selected == index, onClick = { select(index) },
                            icon = item.icon, label = item.label,
                            modifier = Modifier.weight(1f).testTag("bottom_tab_$index"))
                    }
                }
                }
            }
            }
        }
    }
}
