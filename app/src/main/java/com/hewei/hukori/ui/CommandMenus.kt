package com.hewei.hukori.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.ListPreferences
import com.hewei.hukori.ui.design.AppSymbols
import com.hewei.hukori.ui.design.HukoriCompactDialogMargin
import com.hewei.hukori.ui.design.HukoriGlassMenuDivider
import com.hewei.hukori.ui.design.HukoriIconDropdownMenu
import com.hewei.hukori.ui.design.LocalAppearance
import com.hewei.hukori.ui.design.LocalHukoriContentActive
import com.hewei.hukori.ui.design.LocalOverlayBackdrop
import com.hewei.hukori.ui.design.glassBackdrop
import com.hewei.hukori.ui.design.glassStroke
import com.hewei.hukori.ui.design.hukoriContentInteraction
import com.hewei.hukori.ui.design.hukoriIconVector
import com.hewei.hukori.ui.design.isCompactHukoriDialogWindow
import com.hewei.hukori.ui.design.rememberPopupAction
import com.hewei.hukori.ui.design.rememberPopupGlass
import com.hewei.hukori.ui.design.rememberPopupSnapshot
import top.yukonga.miuix.kmp.basic.DropdownDefaults
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.ListPopupDefaults
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.verticalScrollBar
import top.yukonga.miuix.kmp.glass.GlassPopup
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.interfaces.ExperimentalScrollBarApi
import top.yukonga.miuix.kmp.overlay.OverlayListPopup
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixPopupUtils
import kotlin.math.roundToInt

@Composable
internal fun commandMenuMaxHeight(): Dp {
    val density = LocalDensity.current
    val height = LocalWindowInfo.current.containerSize.height
    val insets = WindowInsets.safeDrawing.union(WindowInsets.ime)
    val available = height - insets.getTop(density) - insets.getBottom(density)
    return with(density) { minOf((height * .8f).roundToInt(), available).coerceAtLeast(0).toDp() }
}

private class AnchorBoundsRef(var rect: IntRect = IntRect.Zero)

/**
 * Dual-mode contextual menu anchored to cards, rows or paste areas:
 * - Glass mode: native [GlassPopup] hosted in [TopLayer] with native [GlassPopupItem] and [HukoriGlassMenuDivider].
 * - Ordinary mode: native [OverlayListPopup] with [DropdownImpl] and draggable [verticalScrollBar].
 */
@Composable
internal fun CommandPopup(show: Boolean, dismiss: () -> Unit, entries: List<DropdownEntry>, expandAll: Boolean = false) {
    CommandPopupImpl(show, dismiss, { entries }, expandAll)
}

@Composable
internal fun CommandPopup(show: Boolean, dismiss: () -> Unit, entries: () -> List<DropdownEntry>, expandAll: Boolean = false) {
    CommandPopupImpl(show, dismiss, entries, expandAll)
}

@Composable
private fun CommandPopupImpl(show: Boolean, dismiss: () -> Unit, entries: () -> List<DropdownEntry>, expandAll: Boolean) {
    val anchorRef = remember { AnchorBoundsRef() }
    Box(Modifier.onGloballyPositioned { coordinates ->
        coordinates.parentLayoutCoordinates?.takeIf { it.isAttached }?.boundsInWindow()?.let { bounds ->
            anchorRef.rect = IntRect(
                bounds.left.roundToInt(),
                bounds.top.roundToInt(),
                bounds.right.roundToInt(),
                bounds.bottom.roundToInt(),
            )
        }
    })
    var hostMounted by remember { mutableStateOf(show) }
    val currentShow by rememberUpdatedState(show)
    if (show && !hostMounted) hostMounted = true
    if (!hostMounted) return
    CommandPopupHost(
        show = show,
        dismiss = dismiss,
        entries = entries,
        anchorRef = anchorRef,
        expandAll = expandAll,
        onHostFinished = { if (!currentShow) hostMounted = false },
    )
}

@OptIn(ExperimentalScrollBarApi::class)
@Composable
private fun CommandPopupHost(
    show: Boolean,
    dismiss: () -> Unit,
    entries: () -> List<DropdownEntry>,
    anchorRef: AnchorBoundsRef,
    expandAll: Boolean,
    onHostFinished: () -> Unit,
) {
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val currentDismiss by rememberUpdatedState(dismiss)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    LaunchedEffect(active) {
        if (!active && show) currentDismiss()
    }
    val action = rememberPopupAction(show)
    val open = show && !action.pending
    val snapshot = rememberPopupSnapshot(open, if (open) entries() else emptyList())
    val retainedAnchor = rememberPopupSnapshot(open, anchorRef.rect)
    val scroll = rememberScrollState()
    LaunchedEffect(show) { if (show) scroll.scrollTo(0) }
    val glass = rememberPopupGlass(show, LocalAppearance.current.menusUseGlass)
    val accepting = show && !action.pending && active
    val visible = show && !action.pending && active
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val insets = WindowInsets.safeDrawing.union(WindowInsets.ime)
    val window = LocalWindowInfo.current.containerSize
    val viewport = IntRect(
        insets.getLeft(density, direction),
        insets.getTop(density),
        window.width - insets.getRight(density, direction),
        window.height - insets.getBottom(density),
    )
    val maxWidth = with(density) {
        (window.width - insets.getLeft(this, direction) - insets.getRight(this, direction)).toDp()
    }.minus(24.dp).coerceAtLeast(0.dp)
    val compactGlass = glass && isCompactHukoriDialogWindow()
    val glassMargin = if (compactGlass) HukoriCompactDialogMargin else if (expandAll) 8.dp else GlassPopupDefaults.SafeMargin
    val glassContentPadding = if (compactGlass) HukoriCompactDialogMargin else if (expandAll) 4.dp else GlassPopupDefaults.ContentPaddingVertical
    val verticalMargin = if (glass) glassMargin else 12.dp
    val availableHeight = with(density) {
        (window.height - insets.getTop(this) - insets.getBottom(this)).toDp()
    }.minus(verticalMargin * 2).coerceAtLeast(0.dp)
    val maxHeight = if (expandAll) availableHeight else minOf(commandMenuMaxHeight(), availableHeight)
    val popupAlignment = if (retainedAnchor != IntRect.Zero && retainedAnchor.center.x < window.width / 2) {
        Alignment.Start
    } else {
        Alignment.End
    }
    val requestDismiss = { if (alive && active && show) action.execute(dismiss); Unit }

    if (glass) {
        val source = glassBackdrop(LocalOverlayBackdrop.current, usesGlass = true)
        val visuals = GlassPopupDefaults.visuals().let { it.copy(stroke = glassStroke(it.stroke, usesGlass = true)) }
        val groups = remember(snapshot) { snapshot.filter { it.items.isNotEmpty() } }
        val mounted = remember { mutableStateOf(false) }
        if (visible && !mounted.value) mounted.value = true
        val shown by rememberUpdatedState(visible)
        LaunchedEffect(show, mounted.value) {
            if (!show && !mounted.value) onHostFinished()
        }
        if (mounted.value) {
            MiuixPopupUtils.PopupLayout(
                visible = mounted,
                enableWindowDim = false,
                enableBackHandler = false,
                enterTransition = EnterTransition.None,
                exitTransition = ExitTransition.None,
                renderInRootScaffold = true,
            ) {
                var entered by remember { mutableStateOf(false) }
                LaunchedEffect(visible) {
                    if (visible) {
                        entered = true
                    } else if (!entered) {
                        action.finish()
                        mounted.value = false
                        onHostFinished()
                    } else {
                        entered = false
                    }
                }
                Box(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.ime.only(WindowInsetsSides.Bottom))
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .padding(horizontal = GlassPopupDefaults.SafeMargin - glassMargin),
                ) {
                    GlassPopup(
                        show = entered,
                        onDismissRequest = requestDismiss,
                        anchorBounds = Rect(
                            retainedAnchor.left.toFloat(),
                            retainedAnchor.top.toFloat(),
                            retainedAnchor.right.toFloat(),
                            retainedAnchor.bottom.toFloat(),
                        ),
                        backdrop = source,
                        visuals = visuals,
                        horizontalAlignment = popupAlignment,
                        modifier = Modifier.testTag("command_glass_popup"),
                        sizing = GlassPopupSizing(maxWidth = maxWidth, maxHeight = maxHeight, safeMargin = glassMargin),
                        contentPadding = PaddingValues(vertical = glassContentPadding),
                    ) {
                        DisposableEffect(Unit) {
                            onDispose {
                                if (!shown) {
                                    action.finish()
                                    mounted.value = false
                                    onHostFinished()
                                }
                            }
                        }
                        groups.forEachIndexed { groupIndex, entry ->
                            if (groupIndex > 0) HukoriGlassMenuDivider()
                            entry.items.forEach { item ->
                                val destructive = item.text.startsWith("删除")
                                GlassPopupItem(
                                    text = item.text,
                                    icon = item.hukoriIconVector(),
                                    summary = item.summary,
                                    enabled = entry.enabled && item.enabled,
                                    selected = item.selected,
                                    contentColor = if (destructive) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceContainer,
                                    modifier = Modifier.testTag("command_popup"),
                                    onClick = {
                                        if (alive && active && accepting && action.execute { item.onClick?.invoke() }) {
                                            dismiss()
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        return
    }

    var everShown by remember { mutableStateOf(visible) }
    if (visible && !everShown) everShown = true
    LaunchedEffect(show, everShown) {
        if (!show && !everShown) onHostFinished()
    }
    val palette = DropdownDefaults.dropdownColors()
    val position = remember(retainedAnchor, viewport) {
        object : PopupPositionProvider by ListPopupDefaults.DropdownPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowBounds: IntRect,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
                popupMargin: IntRect,
                alignment: PopupPositionProvider.Align,
            ): IntOffset = ListPopupDefaults.DropdownPositionProvider.calculatePosition(
                retainedAnchor.takeUnless { it == IntRect.Zero } ?: anchorBounds,
                windowBounds.intersect(viewport),
                layoutDirection,
                popupContentSize,
                popupMargin,
                alignment,
            )
        }
    }
    OverlayListPopup(
        show = visible,
        onDismissRequest = requestDismiss,
        popupPositionProvider = position,
        alignment = if (popupAlignment == Alignment.Start) PopupPositionProvider.Align.TopStart else PopupPositionProvider.Align.TopEnd,
        popupModifier = Modifier.testTag("command_ordinary_popup"),
        maxHeight = maxHeight,
        onDismissFinished = { action.finish(); onHostFinished() },
        renderInRootScaffold = true,
    ) {
        Box(
            Modifier
                .widthIn(max = maxWidth)
                .width(IntrinsicSize.Max)
                .heightIn(max = maxHeight)
                .hukoriContentInteraction(accepting)
                .verticalScrollBar(scroll, thumbWidth = 3.dp, thumbMinLength = 24.dp, endPadding = 2.dp),
        ) {
            Column(Modifier.fillMaxWidth().verticalScroll(scroll).testTag("command_popup")) {
                snapshot.forEachIndexed { index, entry ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 12.dp, vertical = 4.dp))
                    entry.items.forEachIndexed { itemIndex, item ->
                        val destructive = item.text.startsWith("删除")
                        Box(Modifier.fillMaxWidth(), propagateMinConstraints = true) {
                            DropdownImpl(
                                item = item,
                                optionSize = entry.items.size,
                                isSelected = item.selected,
                                index = itemIndex,
                                dropdownColors = if (destructive) palette.copy(contentColor = MiuixTheme.colorScheme.error) else palette,
                                enabled = entry.enabled && item.enabled,
                                isFirst = index == 0 && itemIndex == 0,
                                isLast = index == snapshot.lastIndex && itemIndex == entry.items.lastIndex,
                            ) {
                                if (alive && active && accepting && action.execute { item.onClick?.invoke() }) dismiss()
                            }
                        }
                    }
                }
            }
        }
    }
}
