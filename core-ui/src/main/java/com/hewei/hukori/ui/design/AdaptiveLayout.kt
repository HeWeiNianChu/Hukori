package com.hewei.hukori.ui.design

import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme

val LocalPlatformDensity = staticCompositionLocalOf<Density?> { null }

/** Navigation and headers use physical window dp, independently of the app scale. */
@Composable
fun rememberIsWideScreen(): Boolean {
    val size = LocalWindowInfo.current.containerSize
    val density = LocalPlatformDensity.current ?: LocalDensity.current
    return with(density) { size.width.toDp() >= 600.dp }
}

@Composable
fun AdaptiveTopAppBar(
    title: String,
    modifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    color: Color = MiuixTheme.colorScheme.surface,
    subtitle: String = "",
    scrollBehavior: ScrollBehavior? = null,
    isContentScrolled: Boolean? = null,
    navigationIcon: @Composable () -> Unit = {},
    actions: @Composable RowScope.() -> Unit = {},
    bottomContent: @Composable () -> Unit = {},
    fixedTitle: Boolean = false,
) {
    if (LocalAppearance.current.usesGlass) {
        val surfaceColor = MiuixTheme.colorScheme.surface
        val bandBrush = remember(surfaceColor) { top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults.bandBrush(surfaceColor) }
        val resolvedScrolled = isContentScrolled ?: scrollBehavior?.state?.let { it.contentOffset < -1f || it.overscrollOffset < -1f } ?: false
        top.yukonga.miuix.kmp.glass.GlassTopAppBar(
            title = title, subtitle = subtitle, modifier = modifier,
            contentModifier = contentModifier,
            isContentScrolled = resolvedScrolled,
            expandable = !fixedTitle && !rememberIsWideScreen(), backdrop = glassBackdrop(),
            bandBrush = bandBrush,
            bandOverhang = top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults.BandOverhang,
            stroke = glassStroke(top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults.buttonStroke()),
            progressiveBlur = glassEffectsActive() && LocalAppearance.current.topBarBlurStyle == com.hewei.hukori.model.TopBarBlurStyle.PROGRESSIVE,
            titleBlurRadius = if (glassEffectsActive()) top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults.TitleBlurRadius else 0.dp,
            scrollBehavior = scrollBehavior, navigationIcon = navigationIcon, actions = actions,
            bottomContent = bottomContent, titleAlpha = LocalRailTitleAlpha.current,
        )
    } else {
        TopAppBar(title = title, modifier = modifier.then(contentModifier), color = color, subtitle = subtitle,
            expandable = !fixedTitle && !rememberIsWideScreen(),
            scrollBehavior = scrollBehavior, navigationIcon = navigationIcon, actions = actions, bottomContent = bottomContent)
    }
}

/** The fixed wide-screen header has no collapsing search gap. Read progress only in layout. */
@Composable
fun rememberSearchBarTopPadding(scroll: ScrollBehavior): () -> Dp {
    val wide = rememberIsWideScreen()
    return remember(wide, scroll) { { if (wide) 0.dp else 12.dp * (1f - scroll.state.collapsedFraction) } }
}

/** Keep per-frame search geometry out of composition. */
fun Modifier.deferredTopInset(inset: () -> Dp): Modifier = layout { measurable, constraints ->
    val pixels = inset().roundToPx().coerceIn(0, constraints.maxHeight)
    val child = measurable.measure(constraints.offset(vertical = -pixels))
    layout(child.width, child.height + pixels) { child.placeRelative(0, pixels) }
}
