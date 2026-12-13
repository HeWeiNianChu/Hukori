package com.hewei.hukori.screentools.inspire.ui

import android.view.Choreographer
import android.view.View
import androidx.core.widget.NestedScrollView

/** Original edge-drag speed curve, scheduled only on frames during the active gesture. */
class EdgeScroller(private val scrollView: NestedScrollView) : AutoCloseable {
    private val frames = Choreographer.getInstance()
    private val scrollOrigin = IntArray(2)
    private val dragOrigin = IntArray(2)
    private var speed = 0f
    private var posted = false
    private var lastFrame = 0L
    private var remainder = 0f
    private var closed = false
    private val frame = object : Choreographer.FrameCallback {
        override fun doFrame(time: Long) {
            posted = false
            if (closed || speed == 0f || !scrollView.isAttachedToWindow) return
            val elapsed = if (lastFrame == 0L) 16.0 else ((time-lastFrame)/1_000_000.0).coerceIn(0.0, 32.0)
            lastFrame = time
            remainder += speed * (elapsed / 16.0).toFloat()
            val delta = remainder.toInt(); remainder -= delta
            val before = scrollView.scrollY
            scrollView.scrollBy(0, delta)
            if (delta != 0 && scrollView.scrollY == before) { onDragEnd(); return }
            posted = true; frames.postFrameCallback(this)
        }
    }
    fun handleDrag(localY: Float, dragView: View) {
        if (closed || scrollView.height <= 0) return
        scrollView.getLocationOnScreen(scrollOrigin); dragView.getLocationOnScreen(dragOrigin)
        val ratio = (localY + dragOrigin[1] - scrollOrigin[1]) / scrollView.height
        val distance = when { ratio < .05f -> ratio; ratio > .95f -> 1f-ratio; else -> { onDragEnd(); return } }
        val factor = (1f - distance / .05f).coerceIn(0f, 1f)
        speed = (.2f + .8f*factor*factor) * scrollView.resources.displayMetrics.density * if (ratio < .05f) -1 else 1
        if (!posted) { posted = true; lastFrame = 0L; frames.postFrameCallback(frame) }
    }
    fun onDragEnd() { speed=0f; lastFrame=0L; remainder=0f; if (posted) frames.removeFrameCallback(frame); posted=false }
    fun cleanup() = close()
    override fun close() { closed=true; onDragEnd() }
}
