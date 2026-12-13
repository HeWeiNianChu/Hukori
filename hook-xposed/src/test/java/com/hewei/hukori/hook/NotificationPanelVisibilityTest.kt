package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class NotificationPanelVisibilityTest {
    private fun read(fraction: Float? = 0f, state: Int? = 0, doze: Boolean = false, drag: Float? = null,
        height: Float? = 100f, min: Float? = 100f, max: Float? = 500f, fixed: Boolean = false,
        independent: Boolean = false, center: Boolean? = null) = NotificationPanelVisibility.legacy(
        fraction, state, doze, drag, height, min, max, fixed, independent, center)
    @Test fun partialExpansionCountsButCompactQuickTogglesDoNot() {
        assertEquals(true to false, read(fraction = 0.001f))
        assertEquals(true to true, read(fraction = 0.3f, height = 100.1f))
        assertEquals(false to false, read(height = 500f))
    }
    @Test fun lockscreenRestingHeightIsNotAnOpenShadeAndDragIsVisible() {
        assertEquals(false to false, read(fraction = 1f, state = 1, drag = 0f))
        assertEquals(true to false, read(fraction = 1f, state = 1, drag = 0.1f))
        assertEquals(null to false, read(fraction = 1f, state = 1))
        assertEquals(true to true, read(fraction = 1f, state = 1, drag = 0f, height = 300f))
        assertEquals(false to false, read(fraction = 1f, doze = true))
    }
    @Test fun fixedAndIndependentLayoutsHaveDifferentSemantics() {
        assertEquals(true to true, read(fraction = .2f, fixed = true))
        assertEquals(false to true, read(independent = true, center = true))
        assertEquals(true to false, read(fraction = 1f, height = 500f, independent = true, center = false))
    }
    @Test fun MissingStateAndZeroRangeAreNotInventedClosedStates() {
        assertEquals(null to null, read(fraction = null, state = null, height = null))
        assertEquals(true to null, read(fraction = 1f, min = 100f, max = 100f))
        assertEquals(false to null, read(independent = true))
    }
}
