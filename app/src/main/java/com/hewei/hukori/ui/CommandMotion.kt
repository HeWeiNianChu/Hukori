package com.hewei.hukori.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import kotlin.math.roundToInt
import com.hewei.hukori.model.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.anim.folmeSpring
import com.hewei.hukori.ui.design.HukoriDisclosureState
import com.hewei.hukori.ui.design.HukoriReveal

// Existing node reorder timing is separate from disclosure motion.
internal const val CommandMotionMillis = 220

/** Measure the full field, but clip the animated viewport with its own complete rounded outline. */
@Composable internal fun CommandDescription(state: HukoriDisclosureState, content: @Composable () -> Unit) {
    Spacer(Modifier.layout { measurable, constraints ->
        val child = measurable.measure(constraints.copy(minHeight = 0))
        layout(child.width, (4.dp.toPx() * state.progress).roundToInt()) { child.placeRelative(0, 0) }
    })
    HukoriReveal(state, Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
        .background(MiuixTheme.colorScheme.secondaryContainer), content = content)
}

@Composable internal fun CommandSectionTitle(title: String, modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {}) {
    Row(modifier.fillMaxWidth().padding(top = 18.dp, bottom = 6.dp),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
            color = MiuixTheme.colorScheme.onSurface)
        actions()
    }
}

/** The working rule drops a node immediately; only this outgoing visual survives its removal. */
@Stable internal class CommandNodeVisual(fragment: NodeFragment, initialProgress: Float = 1f) {
    val id = fragment.node?.id ?: fragment.trigger!!.id
    var fragment by mutableStateOf(fragment)
    var removing by mutableStateOf(false)
    val height = Animatable(initialProgress)
    var transition: Job? = null
}

@Composable internal fun rememberCommandNodeVisuals(rule: RuleDefinition, kind: CapabilityKind, animateChanges: Boolean): List<CommandNodeVisual> {
    val fragments = when(kind) {
        CapabilityKind.TRIGGER -> rule.triggerInstances().map { NodeFragment(kind, trigger=it) }
        CapabilityKind.CONDITION -> rule.conditions.map { NodeFragment(kind, node=it) }
        CapabilityKind.ACTION -> rule.actions.map { NodeFragment(kind, node=it) }
    }
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf(fragments.map(::CommandNodeVisual)) }
    var previousInput by remember { mutableStateOf(fragments to animateChanges) }
    if (previousInput != (fragments to animateChanges)) {
        previousInput = fragments to animateChanges
        if (!animateChanges) {
            // Reconcile before layout, not in an effect after the first return frame. A covered
            // page must also finish pending removals, rather than replay them on navigation back.
            rows.forEach { it.transition?.cancel() }
            rows = fragments.map(::CommandNodeVisual)
        }
    }
    LaunchedEffect(fragments, animateChanges) {
        if (!animateChanges) return@LaunchedEffect
        val existing = rows.associateBy { it.id }
        val next = fragments.map { fragment ->
            val id = fragment.node?.id ?: fragment.trigger!!.id
            // Existing documents are initialized at 1; only newly inserted IDs start collapsed.
            (existing[id] ?: CommandNodeVisual(fragment, initialProgress = 0f)).also { it.fragment = fragment }
        }.toMutableList()
        val liveIds = next.map { it.id }.toSet()
        // Keep leaving rows before their next surviving neighbour, including rapid deletions.
        rows.forEachIndexed { index, row ->
            if(row.id !in liveIds) {
                val neighbour = rows.drop(index+1).firstOrNull { it.id in liveIds }
                val position = next.indexOfFirst { it === neighbour }.takeIf { it >= 0 } ?: next.size
                next.add(position, row)
            }
        }
        rows = next
        next.forEach { row ->
            val removing = row.id !in liveIds
            if (row.id !in existing || row.removing != removing) {
                row.transition?.cancel()
                row.removing = removing
                // One parent-owned progress animates both directions. It survives lazy disposal,
                // and reverses from its current height if a node is removed/restored mid-animation.
                row.transition = scope.launch {
                    row.height.animateTo(if (removing) 0f else 1f, folmeSpring(damping=1f, response=.3f))
                    if (row.removing) rows = rows.filterNot { it === row }
                }
            }
        }
    }
    return rows
}

// Only the row content fades; the list paints the continuous section surface outside this layer.
@Composable internal fun AnimatedCommandNode(row: CommandNodeVisual, content: @Composable () -> Unit) {
    Layout(content=content, modifier=Modifier.fillMaxWidth().clipToBounds()
        .then(if(row.removing) Modifier.clearAndSetSemantics {} else Modifier)
        .graphicsLayer { alpha=row.height.value }) { measurables, constraints ->
        val child=measurables.single().measure(constraints.copy(minHeight=0))
        layout(child.width, (child.height * row.height.value).roundToInt()) { child.placeRelative(0,0) }
    }
}

/** Reduce the capsule's measured height by ten percent without scaling its text or width. */
internal fun Modifier.compactAddCapsule(): Modifier = layout { measurable, constraints ->
    // The button itself has no vertical padding; reconstruct its former height, then center the
    // unchanged content in 90% of that height. Keeping the old padding would clip text/icons.
    val contentHeight = measurable.minIntrinsicHeight(constraints.maxWidth)
    val margins = ButtonDefaults.InsideMargin
    val naturalHeight = maxOf(ButtonDefaults.MinHeight.roundToPx(), contentHeight +
        margins.calculateTopPadding().roundToPx() + margins.calculateBottomPadding().roundToPx())
    val height = constraints.constrainHeight((naturalHeight * .9f).roundToInt())
    val button = measurable.measure(constraints.copy(minHeight=height, maxHeight=height))
    layout(button.width, button.height) { button.placeRelative(0,0) }
}
