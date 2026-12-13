package com.hewei.hukori.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.CapabilityKind

/** Marks the lazy rows that share one surface, including the permanently visible add area. */
internal data class CommandNodeSurfacePart(val kind: CapabilityKind, val first: Boolean = false, val last: Boolean = false)

/**
 * Paint one opaque, rounded surface per section using this frame's lazy layout. Individual rows
 * remain lazy and can fade/shrink independently without fading the surface or owning its corners.
 * In particular the top arc can span both an outgoing row shorter than 16dp and the add area.
 */
internal fun Modifier.commandNodeSurfaces(state: LazyListState, color: Color, horizontalPadding: Dp): Modifier = drawWithCache {
    val inset = horizontalPadding.toPx()
    val radius = 16.dp.toPx()
    onDrawWithContent {
        val layout = state.layoutInfo
        val items = layout.visibleItemsInfo
        val corners = Path()
        clipRect {
            items.filter { it.contentType is CommandNodeSurfacePart }
                .groupBy { (it.contentType as CommandNodeSurfacePart).kind }
                .forEach { (kind, parts) ->
                    val first = parts.first()
                    val last = parts.last()
                    val heading = items.firstOrNull { it.key == "section:$kind" }
                    // The heading also locates the top when the outgoing first row rounds to 0px.
                    // If the boundary is offscreen, extend it past the viewport without a false arc.
                    val top = when {
                        heading != null -> (heading.offset + heading.size).toFloat()
                        (first.contentType as CommandNodeSurfacePart).first -> first.offset.toFloat()
                        else -> minOf(first.offset.toFloat(), layout.viewportStartOffset - radius)
                    } + layout.beforeContentPadding
                    val bottom = if ((last.contentType as CommandNodeSurfacePart).last)
                        (last.offset + last.size + layout.beforeContentPadding).toFloat()
                    else maxOf(size.height + radius, (last.offset + last.size + layout.beforeContentPadding).toFloat())
                    if (bottom > top) {
                        val bounds = Rect(inset, top, size.width - inset, bottom)
                        val outline = Path().apply { addRoundRect(RoundRect(bounds, CornerRadius(radius))) }
                        drawPath(outline, color)
                        // Clip content at the same outline; a row's rectangular click feedback must
                        // not fill the corners while the section contracts down to its add area.
                        corners.addPath(Path.combine(PathOperation.Difference,
                            Path().apply { addRect(bounds) }, outline))
                    }
                }
            clipPath(corners, ClipOp.Difference) { this@onDrawWithContent.drawContent() }
        }
    }
}
