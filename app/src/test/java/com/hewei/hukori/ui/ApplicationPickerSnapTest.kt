package com.hewei.hukori.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ApplicationPickerSnapTest {
    private fun snap(offsets: List<Int>, velocity: Float = 0f) =
        applicationPickerSnapOffset(offsets, velocity, minimumVelocity = 400f)

    @Test fun cancelledPressBeforeLongRightDragCannotReturnToSets() {
        // Pixel2XL r73: actual 80% right drag reached these page offsets, but the
        // old detector paired UP with a prior cancelled press and reported only 40%.
        assertEquals(-316f, snap(listOf(-316, 1124)), 0f)
    }

    @Test fun slowDragSettlesByVisiblePageInBothDirections() {
        assertEquals(-280f, snap(listOf(-280, 1160)), 0f) // short left: keep apps
        assertEquals(280f, snap(listOf(-1160, 280)), 0f) // long left: choose sets
        assertEquals(280f, snap(listOf(-1160, 280), -10f), 0f) // short right: keep sets
        assertEquals(-280f, snap(listOf(-280, 1160), 10f), 0f) // long right: choose apps
    }

    @Test fun fastReleaseUsesDirectionIncludingReversal() {
        assertEquals(1160f, snap(listOf(-280, 1160), 401f), 0f)
        assertEquals(-1160f, snap(listOf(-1160, 280), -401f), 0f)
        assertEquals(-280f, snap(listOf(-280, 1160), -401f), 0f)
        assertEquals(280f, snap(listOf(-1160, 280), 401f), 0f)
    }

    @Test fun snappedEdgesDoNotCreateAnExtraPage() {
        for (velocity in listOf(-800f, 0f, 800f)) assertEquals(0f, snap(listOf(0), velocity), 0f)
        assertEquals(0f, snap(emptyList()), 0f)
    }
}
