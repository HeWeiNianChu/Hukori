package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.hewei.hukori.ui.design.LocalHukoriLayoutBoundaryLines
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp

/** The enclosing block owns the gap; fields inside a field group use the smaller rhythm. */
internal val FormGeometryKey = androidx.compose.ui.semantics.SemanticsPropertyKey<String>("HukoriFormGeometry")

internal val LocalFormLayoutOwnsSpacing = staticCompositionLocalOf { false }

internal enum class FormContentKind { FIELD, TRANSPARENT_PREFERENCE, OUTLINED_PREFERENCE, SECTION }
internal val FormContentKindKey = SemanticsPropertyKey<String>("HukoriFormContentKind")

// Alignment lines travel through Box, Column and AnimatedVisibility in the same
// measure pass. A parent's spacing must follow the visible edges, not the wrapper.
// Missing boundaries still have to mask inherited interior lines. Unspecified is
// Int.MIN_VALUE: Compose transports inherited lines through Float/layer coordinates,
// so translation need not preserve the sentinel, and min-merging can suppress
// a real leading edge. Keep absent lines on the non-matching side. This finite
// guard leaves ample headroom for Compose's bounded layout coordinates and offsets.
private const val AbsentFormEdge = 1 shl 28
private val firstEdges = FormContentKind.entries.associateWith { HorizontalAlignmentLine(::minOf) }
private val lastEdges = FormContentKind.entries.associateWith { HorizontalAlignmentLine(::maxOf) }

private fun edgeLines(first: FormContentKind?, last: FormContentKind?, height: Int): Map<AlignmentLine, Int> = buildMap {
    for(kind in FormContentKind.entries) {
        // Explicitly mask inherited interior edges; an empty reveal contributes none.
        put(firstEdges.getValue(kind), if(height > 0 && first == kind) 0 else AbsentFormEdge)
        put(lastEdges.getValue(kind), if(height > 0 && last == kind) height else -AbsentFormEdge)
    }
}

private val absentFormEdges = edgeLines(null, null, 0)

internal fun Modifier.formContent(kind: FormContentKind): Modifier = semantics {
    this[FormContentKindKey] = kind.name
}.layout { measurable, constraints ->
    val child = measurable.measure(constraints)
    layout(child.width, child.height, edgeLines(kind, kind, child.height)) { child.placeRelative(0, 0) }
}

private fun Placeable.edgeKind(first: Boolean): FormContentKind {
    val edges = if(first) firstEdges else lastEdges
    val position = if(first) 0 else height
    // Explicit sections and painted containers own the boundary over their children.
    return FormContentKind.entries.asReversed().firstOrNull {
        val edge = this[edges.getValue(it)]
        // A reveal clips its child's bottom while shrinking. Keep that child's
        // kind until it disappears; actual padding still interrupts adjacency.
        edge != AlignmentLine.Unspecified && if(first) edge <= position else edge >= position
    }
        ?: FormContentKind.SECTION
}

@Composable internal fun FormBlocks(modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    FormFlow(12.dp, modifier, content)

@Composable internal fun FormFields(modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    FormFlow(6.dp, modifier, content)

/** Empty reveal slots occupy no gap. The gap contracts with their final pixels, in the same pass. */
@Composable private fun FormFlow(gap: Dp, modifier: Modifier, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalFormLayoutOwnsSpacing provides true, LocalHukoriLayoutBoundaryLines provides absentFormEdges) {
            Layout(content = content, modifier = modifier.fillMaxWidth()) { measurables, constraints ->
                val children = measurables.map { it.measure(constraints.copy(minHeight = 0)) }
                val spacing = gap.roundToPx()
                val fieldSpacing = 6.dp.roundToPx()
                fun separation(before: FormContentKind, after: FormContentKind) = when {
                    before == FormContentKind.TRANSPARENT_PREFERENCE && after == FormContentKind.TRANSPARENT_PREFERENCE -> 0
                    before == FormContentKind.SECTION || after == FormContentKind.SECTION -> spacing
                    before == FormContentKind.FIELD || after == FormContentKind.FIELD -> fieldSpacing
                    else -> spacing
                }
                // Keep a boundary for each possible next kind. This retains the gap
                // between surviving sections while every pixel of an intervening
                // reveal (including both of its gaps) contracts to zero.
                val boundaries = IntArray(FormContentKind.entries.size)
                var y = 0
                val positions = children.map { child ->
                    if(child.height == 0) return@map y
                    val next = child.edgeKind(first = true)
                    val top = maxOf(y, minOf(boundaries[next.ordinal], y + child.height))
                    y = top + child.height
                    val last = child.edgeKind(first = false)
                    for(kind in FormContentKind.entries) {
                        boundaries[kind.ordinal] = maxOf(boundaries[kind.ordinal], y + minOf(separation(last, kind), child.height))
                    }
                    top
                }
                val width = constraints.constrainWidth(children.maxOfOrNull { it.width } ?: 0)
                val height = constraints.constrainHeight(y)
                val visible = children.filter { it.height > 0 }
                layout(width, height, edgeLines(visible.firstOrNull()?.edgeKind(true), visible.lastOrNull()?.edgeKind(false), height)) {
                    children.forEachIndexed { index, child ->
                        child.placeRelative(0, positions[index])
                    }
                }
            }
        }
}

/** Lazy page items must not leave a full gap behind after a reveal becomes empty. */
internal fun Modifier.formItemGap(gap: Dp) = layout { measurable, constraints ->
    val child = measurable.measure(constraints)
    val trailing = minOf(gap.roundToPx(), child.height)
    layout(child.width, constraints.constrainHeight(child.height + trailing)) { child.placeRelative(0, 0) }
}
