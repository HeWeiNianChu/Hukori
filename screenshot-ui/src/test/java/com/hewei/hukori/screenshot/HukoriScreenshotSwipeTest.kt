package com.hewei.hukori.screenshot

import org.junit.Assert.*
import org.junit.Test

class HukoriScreenshotSwipeTest {
    private fun gesture() = HukoriScreenshotSwipe(8f, 20f, 500f).apply { begin(100f, 100f, 0f) }
    @Test fun horizontalSlopAndTwentyDpWorkInBothDirections() {
        for (direction in listOf(-1, 1)) {
            val swipe = gesture()
            assertEquals(0f, swipe.move(100f + 7 * direction, 100f), 0f)
            assertFalse(swipe.dragging)
            assertEquals(19f * direction, swipe.move(100f + 19 * direction, 100f), 0f)
            assertEquals(0, swipe.release(0f, 0f, false))
            swipe.move(100f + 20 * direction, 100f)
            assertEquals(direction, swipe.release(0f, 0f, false))
        }
    }
    @Test fun shortFlingNeedsMatchingHorizontalDirection() {
        for (direction in listOf(-1, 1)) {
            val swipe = gesture(); swipe.move(100f + 12 * direction, 100f)
            assertEquals(direction, swipe.release(700f * direction, 20f, false))
            assertEquals(0, swipe.release(-700f * direction, 20f, false))
            assertEquals(0, swipe.release(700f * direction, 800f, false))
        }
    }
    @Test fun reversalTowardOriginAndCancellationAlwaysReturn() {
        for (direction in listOf(-1, 1)) {
            val swipe = gesture(); swipe.move(100f + 80 * direction, 100f)
            assertEquals(0, swipe.release(900f * direction, 0f, true))
            swipe.move(100f + 60 * direction, 100f)
            assertEquals(0, swipe.release(900f * direction, 0f, false))
            swipe.move(100f + 60 * direction, 100f)
            assertEquals(0, swipe.release(0f, 0f, false))
        }
    }
    @Test fun verticalMotionAndTapsNeverDismiss() {
        val swipe = gesture(); assertEquals(0, swipe.release(1000f, 0f, false))
        swipe.move(104f, 125f); swipe.move(180f, 145f)
        assertFalse(swipe.dragging); assertEquals(0f, swipe.offset, 0f)
        assertEquals(0, swipe.release(1000f, 0f, false))
    }
    @Test fun catchingAReturnKeepsTheDisplayedPosition() {
        val swipe = gesture(); swipe.begin(200f, 100f, 15f)
        assertEquals(15f, swipe.move(204f, 100f), 0f)
        assertEquals(40f, swipe.move(225f, 100f), 0f)
        assertEquals(1, swipe.release(0f, 0f, false))
    }
    @Test fun crossingOriginCanDismissInTheNewDirection() {
        val swipe = gesture(); swipe.move(150f, 100f); swipe.move(70f, 100f)
        assertEquals(-1, swipe.release(-800f, 0f, false))
    }
}
