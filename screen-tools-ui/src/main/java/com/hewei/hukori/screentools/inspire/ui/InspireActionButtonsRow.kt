package com.hewei.hukori.screentools.inspire.ui

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.LinearLayout
import kotlin.math.abs

class InspireActionButtonsRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : LinearLayout(context, attrs, defStyleAttr) {

    interface OnRotationGestureListener {
        fun canRotate(): Boolean
        fun onRotationGestureStart()
        fun onRotationGestureUpdate(deltaDegrees: Float)
        fun onRotationGestureEnd(currentDegrees: Float, velocityX: Float)
        fun onRotationGestureCancel()
    }

    var rotationGestureListener: OnRotationGestureListener? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var initialX = 0f
    private var initialY = 0f
    private var isDragging = false
    private var velocityTracker: VelocityTracker? = null

    private val swipeDistanceFor90Degrees: Float
        get() = 100f * resources.displayMetrics.density

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        // Hidden swipe-to-rotate-and-reset-OCR gesture disabled; rotation uses explicit button.
        return false
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        return super.onTouchEvent(ev)
    }
}
