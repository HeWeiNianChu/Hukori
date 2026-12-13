package com.hewei.hukori.screenshot

import kotlin.math.abs
import kotlin.math.sign

/** Physical left/right motion; independent of preview corner and layout direction. */
internal class HukoriScreenshotSwipe(private val slop: Float, private val distance: Float, private val fling: Float) {
    var offset = 0f; private set
    var dragging = false; private set
    private var vertical = false
    private var downX = 0f
    private var downY = 0f
    private var start = 0f
    private var previousX = 0f
    private var direction = 0f

    fun begin(x: Float, y: Float, initial: Float) {
        downX = x; previousX = x; downY = y; start = initial; offset = initial
        dragging = false; vertical = false; direction = 0f
    }
    fun move(x: Float, y: Float): Float {
        val dx = x - downX; val dy = y - downY
        if (!dragging && !vertical) {
            if (abs(dx) > slop && abs(dx) > abs(dy)) dragging = true
            else if (abs(dy) > slop && abs(dy) >= abs(dx)) vertical = true
        }
        if (dragging) {
            val step = x - previousX
            if (abs(step) > .01f) direction = sign(step)
            offset = start + dx
        }
        previousX = x
        return offset
    }
    fun release(velocityX: Float, velocityY: Float, cancelled: Boolean): Int {
        if (cancelled || !dragging || offset == 0f || sign(offset) != direction) return 0
        val sameFling = abs(velocityX) >= fling && abs(velocityX) > abs(velocityY) && sign(velocityX) == direction
        return if (abs(offset) >= distance || sameFling) direction.toInt() else 0
    }
}
