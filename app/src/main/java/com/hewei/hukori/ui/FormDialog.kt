package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.layout.Layout
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.layout.DialogMotion
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogDefaults
import top.yukonga.miuix.kmp.glass.glassDialogSurface
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.ui.design.glass.LocalBarBackdrop
import top.yukonga.miuix.kmp.window.WindowDialog
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.layout.DialogDefaults
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign

// Description surfaces are independent of the window used by dropdowns.
internal val FormDialogContent = SemanticsPropertyKey<Boolean>("HukoriFormDialogContent")
internal val LocalDialogDescription = staticCompositionLocalOf { false }
private data class FormDialogHeading(val title: String?, val summary: String?, val verticalContentPadding: Dp)
private val LocalFormDialogHeading = staticCompositionLocalOf<FormDialogHeading?> { null }

/** Miuix GlassDialog when hosted inside the app's overlay scaffold; WindowDialog fallback for standalone system windows. */
@Composable internal fun FormDialog(
    show: Boolean,
    modifier: Modifier = Modifier,
    title: String? = null,
    summary: String? = null,
    scrollHeader: Boolean = false,
    handoffInput: Boolean = false,
    onDismissRequest: (() -> Unit)? = null,
    onDismissFinished: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val retainedTitle = rememberPopupSnapshot(show, title)
    val retainedSummary = rememberPopupSnapshot(show, summary)
    val compact = scrollHeader && isCompactHukoriDialogWindow()
    val overlaySource = LocalOverlayBackdrop.current
    val glass = rememberPopupGlass(show)
    val dialogBackdrop = if (glass && !handoffInput) glassBackdrop(overlaySource, usesGlass = true) else null
    val useGlassDialog = dialogBackdrop != null
    if (useGlassDialog) {
        GlassDialog(
            onDismissRequest = { onDismissRequest?.invoke() },
            show = show,
            backdrop = dialogBackdrop,
            modifier = modifier,
            title = retainedTitle.takeUnless { scrollHeader },
            summary = retainedSummary.takeUnless { scrollHeader },
            outsideMargin = if (compact) DpSize(DialogDefaults.outsideMargin.width, HukoriCompactDialogMargin) else DialogDefaults.outsideMargin,
            insideMargin = if (compact) DpSize(DialogDefaults.insideMargin.width, 0.dp) else DialogDefaults.insideMargin,
            stroke = glassStroke(GlassDialogDefaults.stroke(), usesGlass = true),
            onDismissFinished = onDismissFinished,
        ) {
            CompositionLocalProvider(
                LocalFormWindow provides false,
                LocalDialogDescription provides true,
                LocalHukoriGlassInputSurface provides true,
                LocalPreferenceContainer provides PreferenceContainer.NONE,
                LocalHukoriContentActive provides (show && LocalHukoriContentActive.current),
            ) {
                CompositionLocalProvider(LocalFormDialogHeading provides if (scrollHeader) FormDialogHeading(retainedTitle, retainedSummary, if (compact) HukoriCompactDialogMargin else 0.dp) else null) {
                    FormBlocks(Modifier.hukoriContentInteraction(LocalHukoriContentActive.current).semantics { this[FormDialogContent] = true }) { content() }
                }
            }
        }
    } else {
        WindowDialog(show=show, modifier=modifier, title=retainedTitle.takeUnless { scrollHeader }, summary=retainedSummary.takeUnless { scrollHeader },
            outsideMargin=if(compact) DpSize(DialogDefaults.outsideMargin.width, HukoriCompactDialogMargin) else DialogDefaults.outsideMargin,
            insideMargin=if(compact) DpSize(DialogDefaults.insideMargin.width, 0.dp) else DialogDefaults.insideMargin,
            onDismissRequest=onDismissRequest, onDismissFinished=onDismissFinished) {
            FormDialogInputHandoff(handoffInput)
            HukoriWindowAppearance(com.hewei.hukori.R.style.HukoriSystemBarsLight, com.hewei.hukori.R.style.HukoriSystemBarsDark)
            CompositionLocalProvider(LocalFormWindow provides true, LocalDialogDescription provides true,
                LocalHukoriGlassInputSurface provides false,
                LocalPreferenceContainer provides PreferenceContainer.NONE,
                com.hewei.hukori.ui.design.LocalHukoriContentActive provides (show && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)) {
                CompositionLocalProvider(LocalFormDialogHeading provides if (scrollHeader) FormDialogHeading(retainedTitle, retainedSummary, if (compact) HukoriCompactDialogMargin else 0.dp) else null) {
                    FormBlocks(Modifier.hukoriContentInteraction(LocalHukoriContentActive.current).semantics { this[FormDialogContent] = true }) { content() }
                }
            }
        }
    }
}

/** Keep the retiring sheet visible while its child route owns input and accessibility. */
@Composable private fun FormDialogInputHandoff(handoff: Boolean) {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window ?: return
    val mask = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
    val originalFlags = remember(window) { window.attributes.flags and mask }
    val decor = window.decorView
    val originalAccessibility = remember(decor) { decor.importantForAccessibility }
    SideEffect {
        val flags = if (handoff) mask else originalFlags
        if (window.attributes.flags and mask != flags) window.setFlags(flags, mask)
        val accessibility = if (handoff) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else originalAccessibility
        if (decor.importantForAccessibility != accessibility) decor.importantForAccessibility = accessibility
    }
    // Returning to the sheet restores its original bits, including a reversed exit.
    // Disposal belongs to this native Dialog: do not refocus a window being removed.
}

/** Overlay descriptions use dialog colors without moving their menus to a Window host. */
@Composable internal fun FormOverlayDialog(
    show: Boolean,
    modifier: Modifier = Modifier,
    title: String? = null,
    summary: String? = null,
    scrollHeader: Boolean = false,
    onDismissRequest: (() -> Unit)? = null,
    onDismissFinished: (() -> Unit)? = null,
    renderInRootScaffold: Boolean = true,
    content: @Composable () -> Unit,
) {
    val retainedTitle = rememberPopupSnapshot(show, title)
    val retainedSummary = rememberPopupSnapshot(show, summary)
    val compact = scrollHeader && isCompactHukoriDialogWindow()
    val glass = rememberPopupGlass(show)
    val source = if (renderInRootScaffold) LocalOverlayBackdrop.current else LocalBarBackdrop.current
    val dialogBackdrop = if (glass) glassBackdrop(source, usesGlass = true) else null
    if (dialogBackdrop != null) {
        GlassDialog(
            onDismissRequest = { onDismissRequest?.invoke() },
            show = show,
            backdrop = dialogBackdrop,
            modifier = modifier,
            renderInRootScaffold = renderInRootScaffold,
            title = retainedTitle.takeUnless { scrollHeader },
            summary = retainedSummary.takeUnless { scrollHeader },
            outsideMargin = if (compact) DpSize(DialogDefaults.outsideMargin.width, HukoriCompactDialogMargin) else DialogDefaults.outsideMargin,
            insideMargin = if (compact) DpSize(DialogDefaults.insideMargin.width, 0.dp) else DialogDefaults.insideMargin,
            stroke = glassStroke(GlassDialogDefaults.stroke(), usesGlass = true),
            onDismissFinished = onDismissFinished,
        ) {
            CompositionLocalProvider(LocalDialogDescription provides true,
                LocalHukoriGlassInputSurface provides true,
                LocalPreferenceContainer provides PreferenceContainer.NONE,
                com.hewei.hukori.ui.design.LocalHukoriContentActive provides (show && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)) {
                CompositionLocalProvider(LocalFormDialogHeading provides if (scrollHeader) FormDialogHeading(retainedTitle, retainedSummary, if (compact) HukoriCompactDialogMargin else 0.dp) else null) {
                    FormBlocks(Modifier.hukoriContentInteraction(LocalHukoriContentActive.current).semantics { this[FormDialogContent] = true }) { content() }
                }
            }
        }
    } else {
        OverlayDialog(motion = DialogMotion.Default, surface = null,
            show=show, modifier=modifier, title=retainedTitle.takeUnless { scrollHeader }, summary=retainedSummary.takeUnless { scrollHeader },
            outsideMargin=if(compact) DpSize(DialogDefaults.outsideMargin.width, HukoriCompactDialogMargin) else DialogDefaults.outsideMargin,
            insideMargin=if(compact) DpSize(DialogDefaults.insideMargin.width, 0.dp) else DialogDefaults.insideMargin,
            onDismissRequest=onDismissRequest, onDismissFinished=onDismissFinished,
            renderInRootScaffold=renderInRootScaffold) {
            CompositionLocalProvider(LocalDialogDescription provides true,
                LocalHukoriGlassInputSurface provides false,
                LocalPreferenceContainer provides PreferenceContainer.NONE,
                com.hewei.hukori.ui.design.LocalHukoriContentActive provides (show && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)) {
                CompositionLocalProvider(LocalFormDialogHeading provides if (scrollHeader) FormDialogHeading(retainedTitle, retainedSummary, if (compact) HukoriCompactDialogMargin else 0.dp) else null) {
                    FormBlocks(Modifier.hukoriContentInteraction(LocalHukoriContentActive.current).semantics { this[FormDialogContent] = true }) { content() }
                }
            }
        }
    }
}

/** Reserve actions when a readable field also fits; otherwise scroll the same content tree. */
@Composable internal fun FormDialogBody(actions: @Composable () -> Unit, scrollState: ScrollState = rememberScrollState(), modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val heading = LocalFormDialogHeading.current
    HukoriDialogBody(actions = { FormBlocks { actions() } }, scrollState = scrollState, modifier = modifier,
        verticalContentPadding = heading?.verticalContentPadding ?: 0.dp) {
        FormBlocks {
            heading?.title?.let { Text(it, modifier=Modifier.fillMaxWidth(), fontSize=MiuixTheme.textStyles.title4.fontSize,
                fontWeight=FontWeight.Medium, textAlign=TextAlign.Center, color=DialogDefaults.titleColor()) }
            heading?.summary?.let { Text(it, modifier=Modifier.fillMaxWidth(), fontSize=MiuixTheme.textStyles.body1.fontSize,
                textAlign=TextAlign.Center, color=DialogDefaults.summaryColor()) }
            CompositionLocalProvider(LocalFormDialogHeading provides null) { content() }
        }
    }
}

/** Search results keep one viewport after the dialog has reserved its actions and heading. */
@Composable internal fun FormDialogCandidateBody(
    actions: @Composable () -> Unit,
    heading: @Composable () -> Unit,
    shrinkToContent: Boolean = true,
    content: @Composable () -> Unit,
) {
    val title = LocalFormDialogHeading.current
    Column(Modifier.fillMaxWidth().padding(vertical = title?.verticalContentPadding ?: 0.dp)) {
        Box(Modifier.weight(1f, fill = false)) {
            FormCandidateLayout(
                minimumViewport = 64.dp,
                shrinkToContent = shrinkToContent,
                heading = {
                    FormBlocks(Modifier.verticalScroll(rememberScrollState())) {
                        title?.title?.let {
                            Text(
                                it,
                                modifier = Modifier.fillMaxWidth(),
                                fontSize = MiuixTheme.textStyles.title4.fontSize,
                                fontWeight = FontWeight.Medium,
                                textAlign = TextAlign.Center,
                                color = DialogDefaults.titleColor(),
                            )
                        }
                        title?.summary?.let { Text(it, modifier = Modifier.fillMaxWidth(), color = DialogDefaults.summaryColor()) }
                        CompositionLocalProvider(LocalFormDialogHeading provides null) { heading() }
                        Spacer(Modifier.height(6.dp))
                    }
                },
                content = content,
            )
        }
        FormBlocks(Modifier.padding(top = 12.dp)) { actions() }
    }
}

/** The host already consumed insets. Filtering/loading keeps a bounded viewport; sparse lists shrink when requested. */
@Composable internal fun FormCandidateLayout(
    minimumViewport: Dp = 0.dp,
    shrinkToContent: Boolean = false,
    heading: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    Layout(
        content = {
            Box { heading() }
            Box(if (shrinkToContent) Modifier.fillMaxWidth() else Modifier.fillMaxSize()) { content() }
        },
        modifier = Modifier.fillMaxWidth(),
    ) { items, constraints ->
        val reserved = minOf(minimumViewport.roundToPx(), constraints.maxHeight / 3)
        val chrome = items[0].measure(constraints.copy(minHeight = 0, maxHeight = (constraints.maxHeight - reserved).coerceAtLeast(0)))
        val maxViewport = minOf(360.dp.roundToPx(), (constraints.maxHeight - chrome.height).coerceAtLeast(0))
        val body = if (shrinkToContent) {
            items[1].measure(
                Constraints(
                    minWidth = constraints.maxWidth,
                    maxWidth = constraints.maxWidth,
                    minHeight = minOf(minimumViewport.roundToPx(), maxViewport),
                    maxHeight = maxViewport,
                ),
            )
        } else {
            items[1].measure(Constraints.fixed(constraints.maxWidth, maxViewport))
        }
        layout(constraints.maxWidth, chrome.height + body.height) {
            chrome.placeRelative(0, 0)
            body.placeRelative(0, chrome.height)
        }
    }
}
