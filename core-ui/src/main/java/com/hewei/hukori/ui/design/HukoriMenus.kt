package com.hewei.hukori.ui.design

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hewei.hukori.ui.design.glass.LocalBarBackdrop
import top.yukonga.miuix.kmp.basic.DropdownColors
import top.yukonga.miuix.kmp.basic.DropdownDefaults
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.IconButtonDefaults
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassIconDropdownMenu
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.GlassSecondaryPopup
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.glass.GlassTransformPopup
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.layout.CascadingPopupDefaults
import top.yukonga.miuix.kmp.menu.OverlayIconCascadingDropdownMenu
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixPopupUtils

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
    val glass = rememberPopupGlass(expanded, LocalAppearance.current.menusUseGlass)
    val source = if (renderInRootScaffold) LocalOverlayBackdrop.current ?: LocalBarBackdrop.current else LocalBarBackdrop.current

    if (glass) {
        val anchor = rememberGlassPopupAnchor()
        val useGlassCircleButton = (topBarButton || LocalInTopAppBar.current) && LocalAppearance.current.usesGlass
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
        val mounted = remember { mutableStateOf(false) }
        val popupShow = expanded && active
        if (popupShow && !mounted.value) mounted.value = true
        if (mounted.value) {
            val guardedEntries = rememberHukoriDropdownEntries(entries, active && expanded)
            val visuals = GlassPopupDefaults.visuals().let { it.copy(stroke = glassStroke(it.stroke, usesGlass = true)) }
            val sizing = remember(maxHeight) {
                if (maxHeight != null) GlassPopupSizing(maxHeight = maxHeight) else GlassPopupSizing()
            }
            val hasIcons = remember(guardedEntries) {
                fun anyIcon(items: List<DropdownItem>): Boolean =
                    items.any { it.hukoriIconVector() != null || it.children?.let(::anyIcon) == true }
                guardedEntries.any { anyIcon(it.items) }
            }
            val currentShown by rememberUpdatedState(popupShow)
            MiuixPopupUtils.PopupLayout(
                visible = mounted,
                enableWindowDim = false,
                enableBackHandler = false,
                enterTransition = EnterTransition.None,
                exitTransition = ExitTransition.None,
                renderInRootScaffold = renderInRootScaffold,
            ) {
                var entered by remember { mutableStateOf(false) }
                LaunchedEffect(popupShow) {
                    if (popupShow) {
                        entered = true
                    } else if (!entered) {
                        mounted.value = false
                    } else {
                        entered = false
                    }
                }
                Box(Modifier.fillMaxSize()) {
                    if (hasIcons) {
                        HukoriGlassIconCascadingMenu(
                            show = entered,
                            onDismissRequest = { setExpanded(false) },
                            onDismissFinished = { if (!currentShown) mounted.value = false },
                            anchor = anchor,
                            anchorContent = content,
                            entries = guardedEntries,
                            backdrop = glassBackdrop(source, usesGlass = true),
                            sizing = sizing,
                            horizontalAlignment = horizontalAlignment,
                            visuals = visuals,
                            collapseOnSelection = collapseOnSelection,
                        )
                    } else {
                        GlassIconDropdownMenu(
                            show = entered,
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
                        LaunchedEffect(popupShow) {
                            if (!popupShow) {
                                kotlinx.coroutines.delay(450)
                                if (!currentShown) mounted.value = false
                            }
                        }
                    }
                }
            }
        }
        return
    }

    val guardedEntries = rememberHukoriDropdownEntries(entries, active && expanded)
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
        fun guard(item: DropdownItem, groupEnabled: Boolean): DropdownItem {
            val copied = item.copy(
                onClick = item.onClick?.let { action ->
                    {
                        if (alive && active && groupEnabled && item.enabled) action()
                    }
                },
                children = item.children?.map { guard(it, groupEnabled && item.enabled) },
            )
            MenuItemIcons[item]?.let { MenuItemIcons[copied] = it }
            return copied
        }
        entries.map { entry -> entry.copy(items = entry.items.map { guard(it, entry.enabled) }) }
    }
}

/** Native GlassTransformPopup + GlassSecondaryPopup menu preserving leading [ImageVector] icons. */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.HukoriGlassIconCascadingMenu(
    show: Boolean,
    onDismissRequest: () -> Unit,
    onDismissFinished: () -> Unit,
    anchor: top.yukonga.miuix.kmp.glass.GlassPopupAnchor,
    anchorContent: @Composable () -> Unit,
    entries: List<DropdownEntry>,
    backdrop: top.yukonga.miuix.kmp.blur.Backdrop?,
    sizing: GlassPopupSizing,
    horizontalAlignment: Alignment.Horizontal,
    visuals: top.yukonga.miuix.kmp.glass.GlassPopupVisuals,
    collapseOnSelection: Boolean,
) {
    val density = LocalDensity.current
    var submenu by remember { mutableStateOf(false) }
    var submenuPresent by remember { mutableStateOf(false) }
    val submenuPathState = remember { mutableStateOf<Pair<Int, Int>?>(null) }
    val submenuPath = submenuPathState.value
    var submenuAnchor by remember { mutableStateOf(Rect.Zero) }
    var primaryWidth by remember { mutableStateOf(GlassPopupDefaults.MinWidth) }
    LaunchedEffect(show) {
        if (!show) {
            submenu = false
            submenuPresent = false
            submenuPathState.value = null
        }
    }
    val groups = remember(entries) { entries.filter { it.items.isNotEmpty() } }
    val submenuEntry = submenuPath?.let { groups.getOrNull(it.first) }
    val submenuItem = submenuPath?.let { submenuEntry?.items?.getOrNull(it.second) }
    val submenuShown = show && submenu && !submenuItem?.children.isNullOrEmpty()
    val arrowTurn = CascadingPopupDefaults.arrowRotation(LocalLayoutDirection.current)
    val submenuArrow = animateFloatAsState(
        targetValue = if (submenuShown) arrowTurn else 0f,
        animationSpec = CascadingPopupDefaults.arrowSpring(submenuShown),
    )
    val primaryBackdrop = rememberLayerBackdrop()
    val secondaryActive = submenuShown || submenuPresent

    Box(if (secondaryActive) Modifier.matchParentSize().layerBackdrop(primaryBackdrop) else Modifier.matchParentSize()) {
        GlassTransformPopup(
            show = show,
            onDismissRequest = {
                submenu = false
                onDismissRequest()
            },
            anchor = anchor,
            backdrop = backdrop,
            anchorContent = anchorContent,
            stacked = submenuShown,
            sizing = sizing,
            horizontalAlignment = horizontalAlignment,
            visuals = visuals,
            onMeasured = { primaryWidth = with(density) { it.width.toDp() } },
        ) {
            DisposableEffect(Unit) { onDispose { onDismissFinished() } }
            groups.forEachIndexed { groupIndex, entry ->
                if (groupIndex > 0) HukoriGlassMenuDivider()
                entry.items.forEachIndexed { itemIndex, item ->
                    val children = item.children.orEmpty()
                    val hasChildren = children.isNotEmpty()
                    val rowBoundsState = if (hasChildren) remember(groupIndex, itemIndex) { mutableStateOf(Rect.Zero) } else null
                    val arrowRotationProvider = remember(groupIndex, itemIndex, submenuArrow, anchor) {
                        {
                            val path = submenuPathState.value
                            if (path?.first == groupIndex && path.second == itemIndex) {
                                submenuArrow.value * (1f - anchor.secondaryBackProgress)
                            } else 0f
                        }
                    }
                    val destructive = item.text.startsWith("删除")
                    GlassPopupItem(
                        text = item.text,
                        icon = item.hukoriIconVector(),
                        summary = item.summary,
                        enabled = entry.enabled && item.enabled,
                        selected = item.selected,
                        contentColor = if (destructive) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceContainer,
                        showArrow = hasChildren,
                        arrowRotation = arrowRotationProvider,
                        modifier = if (rowBoundsState != null) {
                            Modifier.onGloballyPositioned { coords ->
                                if (!submenuPresent && coords.isAttached) rowBoundsState.value = coords.boundsInWindow()
                            }
                        } else Modifier,
                        onClick = {
                            if (hasChildren) {
                                if (show && !submenuPresent) {
                                    submenuAnchor = rowBoundsState?.value ?: Rect.Zero
                                    submenuPathState.value = groupIndex to itemIndex
                                    submenuPresent = true
                                    submenu = true
                                }
                            } else {
                                item.onClick?.invoke()
                                if (collapseOnSelection) {
                                    submenu = false
                                    onDismissRequest()
                                }
                            }
                        },
                    )
                }
            }
        }
    }
    if (submenuItem != null && !submenuItem.children.isNullOrEmpty()) {
        val secondarySizing = remember(primaryWidth, sizing) {
            sizing.copy(minWidth = maxOf(sizing.minWidth, primaryWidth))
        }
        GlassSecondaryPopup(
            show = submenuShown,
            onDismissRequest = { submenu = false },
            anchorBounds = submenuAnchor,
            backdrop = backdrop,
            materialAnchor = anchor,
            sizing = secondarySizing,
            visuals = visuals,
            onDismissFinished = {
                submenuPresent = false
                submenuPathState.value = null
            },
        ) {
            submenuItem.children.orEmpty().forEach { child ->
                val destructive = child.text.startsWith("删除")
                GlassPopupItem(
                    text = child.text,
                    icon = child.hukoriIconVector(),
                    summary = child.summary,
                    enabled = (submenuEntry?.enabled != false) && submenuItem.enabled && child.enabled,
                    selected = child.selected,
                    contentColor = if (destructive) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceContainer,
                    onClick = {
                        child.onClick?.invoke()
                        if (collapseOnSelection) {
                            submenu = false
                            onDismissRequest()
                        }
                    },
                )
            }
        }
    }
}
