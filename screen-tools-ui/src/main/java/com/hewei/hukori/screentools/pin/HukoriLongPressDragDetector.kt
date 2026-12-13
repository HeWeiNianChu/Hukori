package com.hewei.hukori.screentools.pin

import android.annotation.SuppressLint
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs

/** GestureEVO's tap/long-press/move split, with cancellation owned by its bound list row. */
internal class HukoriLongPressDragDetector(
    private val view: View,
    private val onLongPress: () -> Unit,
    private val onDragSend: () -> Boolean,
    private val onLongPressUp: () -> Unit,
    private val onGestureFinished: () -> Unit,
) : View.OnTouchListener, AutoCloseable {
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var active = false
    private var closed = false
    private var longPressed = false
    private var dragging = false
    private val longPress = Runnable {
        if (active && !closed && view.isAttachedToWindow) {
            longPressed = true
            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            view.parent?.requestDisallowInterceptTouchEvent(true)
            onLongPress()
        }
    }
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (closed) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                finishGesture()
                downX = event.rawX; downY = event.rawY; active = true
                view.postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
            }
            MotionEvent.ACTION_MOVE -> {
                val moved = abs(event.rawX - downX) > slop || abs(event.rawY - downY) > slop
                if (!longPressed && moved) view.removeCallbacks(longPress)
                if (longPressed && !dragging && moved) { dragging = true; return onDragSend() }
                return longPressed
            }
            MotionEvent.ACTION_UP -> {
                val handled = longPressed || dragging
                if (longPressed && !dragging) onLongPressUp()
                finishGesture()
                return handled
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> finishGesture()
        }
        return false
    }
    private fun finishGesture() {
        view.removeCallbacks(longPress)
        view.parent?.requestDisallowInterceptTouchEvent(false)
        val wasActive = active
        active = false; longPressed = false; dragging = false
        if (wasActive) onGestureFinished()
    }
    override fun close() { closed = true; finishGesture() }
}
