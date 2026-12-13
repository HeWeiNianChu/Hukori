package com.hewei.hukori.ui.design

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import com.hewei.hukori.ui.design.glass.LocalBarBackdrop
import top.yukonga.miuix.kmp.basic.DropdownColors
import top.yukonga.miuix.kmp.basic.DropdownDefaults
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.IconButtonDefaults
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.menu.OverlayIconCascadingDropdownMenu

/**
 * Dual-mode icon dropdown menu:
 * - Glass mode: uses Miuix native [GlassIconDropdownMenu] hosted in [TopLayer] with
 *   [glassPopupAnchor] / [glassPopupAnchorContent] morphing transition (and [GlassIconButton]
 *   when [topBarButton] is true, matching Mishka).
 * - Ordinary mode: uses native [OverlayIconCascadingDropdownMenu].
 */
@Composable
fun HukoriIconDropdownMenu(
    entries: List<DropdownEntry>,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    maxHeight: Dp? = null,
    dropdownColors: DropdownColors = DropdownDefaults.dropdownColors(),
    renderInRootScaffold: Boolean = true,
    collapseOnSelection: Boolean = true,
    onExpandedChange: ((Boolean) -> Unit)? = null,
    backgroundColor: Color = Color.Unspecified,
    cornerRadius: Dp = IconButtonDefaults.CornerRadius,
    minHeight: Dp = IconButtonDefaults.MinHeight,
    minWidth: Dp = IconButtonDefaults.MinWidth,
    topBarButton: Boolean = false,
    horizontalAlignment: Alignment.Horizontal = Alignment.End,
    content: @Composable () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var alive by remember { mutableStateOf(true) }
    val active = enabled && LocalHukoriContentActive.current
    val currentOnExpandedChange by rememberUpdatedState(onExpandedChange)
    DisposableEffect(Unit) { onDispose { alive = false } }
    LaunchedEffect(active) {
        if (!active && expanded) {
            expanded = false
            currentOnExpandedChange?.invoke(false)
        }
    }
    fun setExpanded(next: Boolean) {
        if (expanded != next) {
            expanded = next
            currentOnExpandedChange?.invoke(next)
        }
    }
    val guardedEntries = rememberHukoriDropdownEntries(entries, active && expanded)
    val glass = rememberPopupGlass(expanded, LocalAppearance.current.menusUseGlass)
    val source = if (renderInRootScaffold) LocalOverlayBackdrop.current ?: LocalBarBackdrop.current else LocalBarBackdrop.current

    if (glass) {
        val anchor = rememberGlassPopupAnchor()
        val visuals = GlassPopupDefaults.visuals().let { it.copy(stroke = glassStroke(it.stroke, usesGlass = true)) }
        val sizing = remember(maxHeight) {
            if (maxHeight != null) GlassPopupSizing(maxHeight = maxHeight) else GlassPopupSizing()
        }
        val useGlassCircleButton = topBarButton && LocalAppearance.current.usesGlass
        if (useGlassCircleButton) {
            GlassIconButton(
                onClick = { if (alive && active) setExpanded(true) },
                modifier = modifier
                    .hukoriContentInteraction(active)
                    .glassPopupAnchor(
                        anchor = anchor,
                        cornerRadius = GlassTopAppBarDefaults.ButtonSize / 2,
                    ),
            ) {
                Box(Modifier.glassPopupAnchorContent(anchor)) {
                    content()
                }
            }
        } else {
            IconButton(
                onClick = { if (alive && active) setExpanded(true) },
                enabled = enabled,
                holdDownState = expanded,
                backgroundColor = backgroundColor,
                cornerRadius = cornerRadius,
                minHeight = minHeight,
                minWidth = minWidth,
                modifier = modifier
                    .hukoriContentInteraction(active)
                    .glassPopupAnchor(
                        anchor = anchor,
                        cornerRadius = cornerRadius,
                    ),
            ) {
                Box(Modifier.glassPopupAnchorContent(anchor)) {
                    content()
                }
            }
        }
        TopLayer {
            GlassIconDropdownMenu(
                show = expanded && active,
                onDismissRequest = { setExpanded(false) },
                anchor = anchor,
                anchorContent = content,
                entries = guardedEntries,
                backdrop = glassBackdrop(source, usesGlass = true),
                sizing = sizing,
                horizontalAlignment = horizontalAlignment,
                visuals = visuals,
                collapseOnSelection = collapseOnSelection,
            )
        }
        return
    }

    OverlayIconCascadingDropdownMenu(
        entries = guardedEntries,
        surface = null,
        modifier = modifier.hukoriContentInteraction(active),
        enabled = enabled,
        maxHeight = maxHeight,
        dropdownColors = dropdownColors,
        renderInRootScaffold = renderInRootScaffold,
        collapseOnSelection = collapseOnSelection,
        onExpandedChange = ::setExpanded,
        backgroundColor = backgroundColor,
        cornerRadius = cornerRadius,
        minHeight = minHeight,
        minWidth = minWidth,
        content = content,
    )
}

@Composable
fun HukoriIconDropdownMenu(
    entry: DropdownEntry,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    maxHeight: Dp? = null,
    dropdownColors: DropdownColors = DropdownDefaults.dropdownColors(),
    renderInRootScaffold: Boolean = true,
    collapseOnSelection: Boolean = true,
    onExpandedChange: ((Boolean) -> Unit)? = null,
    backgroundColor: Color = Color.Unspecified,
    cornerRadius: Dp = IconButtonDefaults.CornerRadius,
    minHeight: Dp = IconButtonDefaults.MinHeight,
    minWidth: Dp = IconButtonDefaults.MinWidth,
    topBarButton: Boolean = false,
    horizontalAlignment: Alignment.Horizontal = Alignment.End,
    content: @Composable () -> Unit,
) = HukoriIconDropdownMenu(
    entries = listOf(entry),
    modifier = modifier,
    enabled = enabled,
    maxHeight = maxHeight,
    dropdownColors = dropdownColors,
    renderInRootScaffold = renderInRootScaffold,
    collapseOnSelection = collapseOnSelection,
    onExpandedChange = onExpandedChange,
    backgroundColor = backgroundColor,
    cornerRadius = cornerRadius,
    minHeight = minHeight,
    minWidth = minWidth,
    topBarButton = topBarButton,
    horizontalAlignment = horizontalAlignment,
    content = content,
)

/** Leaf callbacks stay guarded even when a native popup retains its last rendered entries. */
@Composable
internal fun rememberHukoriDropdownEntries(entries: List<DropdownEntry>, accepting: Boolean): List<DropdownEntry> {
    val active by rememberUpdatedState(accepting && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    return remember(entries) {
        fun guard(item: DropdownItem, groupEnabled: Boolean): DropdownItem = item.copy(
            onClick = item.onClick?.let { action ->
                {
                    if (alive && active && groupEnabled && item.enabled) action()
                }
            },
            children = item.children?.map { guard(it, groupEnabled && item.enabled) },
        )
        entries.map { entry -> entry.copy(items = entry.items.map { guard(it, entry.enabled) }) }
    }
}
