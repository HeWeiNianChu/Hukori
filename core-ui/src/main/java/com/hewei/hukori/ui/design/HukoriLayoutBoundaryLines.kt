package com.hewei.hukori.ui.design

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.HorizontalAlignmentLine
import androidx.compose.ui.layout.Placeable

/** Lines a layout owner needs forwarded from the current content, with explicit absent values. */
val LocalHukoriLayoutBoundaryLines = staticCompositionLocalOf<Map<AlignmentLine, Int>> { emptyMap() }

internal fun Placeable.hukoriBoundaryLines(
    boundaries: Map<AlignmentLine, Int>,
    visible: Boolean,
    offsetY: Int = 0,
): Map<AlignmentLine, Int> = if (!visible) boundaries else boundaries.mapValues { (line, absent) ->
    val value = this[line]
    if (value == AlignmentLine.Unspecified) absent
    else value + if (line is HorizontalAlignmentLine) offsetY else 0
}
