package com.hewei.hukori.ui.design

import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Offset

/**
 * A child keeps movement remaining after its own recognizer, including at scroll boundaries.
 * The official pager handles arbitration and settling; this boundary contains no pager engine.
 */
fun Modifier.hukoriMainPagerGestureOwner(): Modifier = nestedScroll(ChildHorizontalBoundary)
    .pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                event.changes.forEach { change ->
                    if (change.pressed && change.position != change.previousPosition) change.consume()
                }
            }
        }
    }

private object ChildHorizontalBoundary : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) = Offset(available.x, 0f)
}
