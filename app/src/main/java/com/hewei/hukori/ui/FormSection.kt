package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.HukoriDisclosureState
import com.hewei.hukori.ui.design.LocalHukoriContentActive
import com.hewei.hukori.ui.design.rememberHukoriDisclosureState
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val LocalFormSectionDepth = staticCompositionLocalOf { 0 }

@Composable internal fun ExpansionChevron(state: HukoriDisclosureState, modifier: Modifier = Modifier) {
    Icon(com.hewei.hukori.ui.design.AppSymbols.ExpandMore, null,
        modifier.size(20.dp).testTag("form_expansion_chevron").graphicsLayer { rotationZ = 180f * state.progress },
        tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
}

/** A heading is visually lighter than the settings it reveals. Only its press state has a surface. */
@Composable internal fun DisclosureHeading(
    title: String, state: HukoriDisclosureState, onToggle: () -> Unit,
    modifier: Modifier = Modifier, summary: String? = null, nested: Boolean = false,
    chevronModifier: Modifier = Modifier, errorSummary: Boolean = false,
) {
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
        .clickable(enabled = active, role = Role.Button, onClickLabel = if (state.expanded) "收起$title" else "展开$title") {
            if (alive && active) onToggle()
        }.semantics { heading(); stateDescription = if (state.expanded) "已展开" else "已折叠" }
        .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = if (nested) 14.sp else 16.sp, fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.onSurface)
            summary?.takeIf(String::isNotBlank)?.let {
                Text(it, style = MiuixTheme.textStyles.body2,
                    color = if (errorSummary) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
        }
        Spacer(Modifier.width(12.dp))
        ExpansionChevron(state, chevronModifier)
    }
}

@Composable internal fun FormSection(
    title: String, initial: Boolean = false, collapsible: Boolean = true, summary: String? = null,
    modifier: Modifier = Modifier, expanded: Boolean? = null, onExpandedChange: ((Boolean) -> Unit)? = null,
    errorSummary: Boolean = false,
    content: @Composable () -> Unit,
) {
    var savedExpanded by rememberSaveable { mutableStateOf(initial || !collapsible) }
    val open = !collapsible || (expanded ?: savedExpanded)
    val motion = rememberHukoriDisclosureState(open, HukoriDisclosureScene.FormSection)
    val depth = LocalFormSectionDepth.current
    Column(modifier.fillMaxWidth().padding(bottom = if (LocalFormLayoutOwnsSpacing.current) 0.dp else 12.dp)
        .formContent(FormContentKind.SECTION)) {
        if (collapsible) {
            DisclosureHeading(
                title,
                motion,
                onToggle = { if (onExpandedChange != null) onExpandedChange(!open) else savedExpanded = !open },
                modifier = Modifier.testTag("form_section_$title"),
                summary = summary,
                nested = depth > 0,
                errorSummary = errorSummary,
            )
        } else {
            Column(
                Modifier
                    .fillMaxWidth()
                    .semantics { heading() }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(
                    title,
                    fontSize = if (depth > 0) 14.sp else 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                summary?.takeIf(String::isNotBlank)?.let {
                    Text(it, style = MiuixTheme.textStyles.body2,
                        color = if (errorSummary) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }
        }
        HukoriReveal(motion) {
            CompositionLocalProvider(LocalFormSectionDepth provides depth + 1) {
                FormBlocks(Modifier.fillMaxWidth().padding(top = 4.dp), content = content)
            }
        }
    }
}
