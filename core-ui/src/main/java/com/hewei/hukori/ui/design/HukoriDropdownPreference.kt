package com.hewei.hukori.ui.design

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hewei.hukori.ui.design.glass.LocalBarBackdrop
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDropdownPopup
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.glassPopupAnchorValue
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.overlay.OverlayCascadingListPopup
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixPopupUtils
import top.yukonga.miuix.kmp.window.WindowCascadingListPopup

/**
 * Dual-mode dropdown preference:
 * - Glass mode (non-window): uses Miuix native [GlassDropdownPreference] / [GlassDropdownPopup]
 *   with [GlassPopupItem] and arc morph motion.
 * - Ordinary / standalone Window mode: uses native [OverlayCascadingListPopup] / [WindowCascadingListPopup].
 */
@Composable
fun HukoriDropdownPreference(
    title: String,
    entries: List<DropdownEntry>,
    modifier: Modifier = Modifier,
    summary: String? = null,
    enabled: Boolean = true,
    showValue: Boolean = true,
    window: Boolean = false,
    collapseOnSelection: Boolean = true,
    dismissLabel: String? = null,
) {
    var expanded by remember { mutableStateOf(false) }
    var held by remember { mutableStateOf(false) }
    var alive by remember { mutableStateOf(true) }
    val active by rememberUpdatedState(enabled && LocalHukoriContentActive.current)
    DisposableEffect(Unit) { onDispose { alive = false } }
    LaunchedEffect(active) { if (!active) expanded = false }
    val glass = rememberPopupGlass(expanded, LocalAppearance.current.menusUseGlass) && !window
    val source = LocalOverlayBackdrop.current ?: LocalBarBackdrop.current
    val guardedEntries = rememberHukoriDropdownEntries(entries, active && expanded)
    val available = enabled && entries.any { it.items.isNotEmpty() }
    val color = if (available) MiuixTheme.colorScheme.onSurfaceVariantActions else MiuixTheme.colorScheme.disabledOnSecondaryVariant

    if (glass) {
        val anchor = rememberGlassPopupAnchor()
        var rowBounds by remember { mutableStateOf(Rect.Zero) }
        val haptic = LocalHapticFeedback.current
        val visuals = GlassPopupDefaults.visuals().let { it.copy(stroke = glassStroke(it.stroke, usesGlass = true)) }
        val groups = remember(guardedEntries) { guardedEntries.filter { it.items.isNotEmpty() } }
        BasicComponent(
            title = title,
            summary = summary,
            modifier = modifier.onGloballyPositioned { coords ->
                if (coords.isAttached) rowBounds = coords.boundsInWindow()
            },
            enabled = available,
            holdDownState = expanded,
            role = Role.DropdownList,
            onClick = {
                if (active && alive && available) {
                    expanded = !expanded
                    if (expanded) haptic.performHapticFeedback(HapticFeedbackType.ContextClick)
                }
            },
            endActions = {
                Row(
                    modifier = Modifier.glassPopupAnchorValue(anchor),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showValue) {
                        entries.flatMap { it.items }.firstOrNull { it.selected }?.text?.let {
                            Text(
                                text = it,
                                modifier = Modifier.padding(end = 8.dp).widthIn(max = 160.dp).weight(1f, fill = false),
                                fontSize = MiuixTheme.textStyles.body2.fontSize,
                                color = color,
                                textAlign = TextAlign.End,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    DropdownArrowEndAction(actionColor = color)
                }
            },
        )
        val mounted = remember { mutableStateOf(false) }
        val popupShow = expanded && available && active
        if (popupShow && !mounted.value) mounted.value = true
        if (mounted.value) {
            val currentShown by rememberUpdatedState(popupShow)
            MiuixPopupUtils.PopupLayout(
                visible = mounted,
                enableWindowDim = false,
                enableBackHandler = false,
                enterTransition = EnterTransition.None,
                exitTransition = ExitTransition.None,
                renderInRootScaffold = true,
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
                    GlassDropdownPopup(
                        show = entered,
                        onDismissRequest = { expanded = false },
                        anchorBounds = rowBounds,
                        backdrop = glassBackdrop(source, usesGlass = true),
                        anchor = anchor,
                        visuals = visuals,
                    ) {
                        DisposableEffect(Unit) {
                            onDispose { if (!currentShown) mounted.value = false }
                        }
                        groups.forEachIndexed { groupIndex, entry ->
                            if (groupIndex > 0) HukoriGlassMenuDivider()
                            entry.items.forEach { item ->
                                GlassPopupItem(
                                    text = item.text,
                                    icon = item.hukoriIconVector(),
                                    summary = item.summary,
                                    enabled = entry.enabled && item.enabled,
                                    selected = item.selected,
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                                        item.onClick?.invoke()
                                        if (collapseOnSelection) expanded = false
                                    },
                                )
                            }
                        }
                        if (!dismissLabel.isNullOrBlank()) {
                            HukoriGlassMenuDivider()
                            GlassPopupItem(
                                text = dismissLabel,
                                onClick = {
                                    haptic.performHapticFeedback(HapticFeedbackType.Confirm)
                                    expanded = false
                                },
                            )
                        }
                    }
                }
            }
        }
        return
    }

    val ordinaryEntries = if (!dismissLabel.isNullOrBlank()) {
        guardedEntries + DropdownEntry(
            listOf(DropdownItem(dismissLabel, onClick = { expanded = false })),
        )
    } else {
        guardedEntries
    }

    BasicComponent(
        title = title,
        summary = summary,
        modifier = modifier,
        enabled = available,
        holdDownState = held,
        role = Role.DropdownList,
        onClick = { if (active && alive && available) { expanded = !expanded; if (expanded) held = true } },
        endActions = {
            if (showValue) entries.flatMap { it.items }.firstOrNull { it.selected }?.text?.let {
                Text(
                    it,
                    Modifier.padding(end = 8.dp).widthIn(max = 160.dp).align(Alignment.CenterVertically).weight(1f, fill = false),
                    fontSize = MiuixTheme.textStyles.body2.fontSize,
                    color = color,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Box {
                Row { DropdownArrowEndAction(actionColor = color) }
                if (window) WindowCascadingListPopup(
                    show = expanded,
                    entries = ordinaryEntries,
                    popupModifier = Modifier.hukoriWindowAppearance(),
                    onDismissRequest = { expanded = false },
                    onDismissFinished = { held = false },
                    collapseOnSelection = collapseOnSelection,
                    surface = null,
                ) else OverlayCascadingListPopup(
                    show = expanded,
                    entries = ordinaryEntries,
                    onDismissRequest = { expanded = false },
                    onDismissFinished = { held = false },
                    collapseOnSelection = collapseOnSelection,
                    surface = null,
                )
            }
        },
    )
}

@Composable
fun HukoriDropdownPreference(
    title: String,
    entry: DropdownEntry,
    modifier: Modifier = Modifier,
    summary: String? = null,
    enabled: Boolean = true,
    showValue: Boolean = true,
    window: Boolean = false,
    collapseOnSelection: Boolean = true,
) = HukoriDropdownPreference(title, listOf(entry), modifier, summary, enabled, showValue, window, collapseOnSelection)

@Composable
fun HukoriDropdownPreference(
    title: String,
    items: List<String>,
    selectedIndex: Int,
    onSelectedIndexChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    summary: String? = null,
    enabled: Boolean = true,
    showValue: Boolean = true,
    window: Boolean = false,
) {
    val change by rememberUpdatedState(onSelectedIndexChange)
    val active by rememberUpdatedState(enabled && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }

    val glass = LocalAppearance.current.menusUseGlass && !window
    if (glass && (!showValue || items.all { it.length <= 10 })) {
        val source = LocalOverlayBackdrop.current ?: LocalBarBackdrop.current
        val visuals = GlassPopupDefaults.visuals().let { it.copy(stroke = glassStroke(it.stroke, usesGlass = true)) }
        GlassDropdownPreference(
            onSelectedIndexChange = { index -> if (alive && active) change(index) },
            items = items,
            selectedIndex = selectedIndex,
            title = title,
            backdrop = glassBackdrop(source, usesGlass = true),
            modifier = modifier.hukoriContentInteraction(active),
            enabled = active,
            showValue = showValue,
            summary = summary,
            visuals = visuals,
        )
        return
    }

    val entry = remember(items, selectedIndex) {
        DropdownEntry(items.mapIndexed { index, value ->
            DropdownItem(value, selected = index == selectedIndex, onClick = { if (alive && active) change(index) })
        })
    }
    HukoriDropdownPreference(title, entry, modifier, summary, enabled, showValue, window)
}
