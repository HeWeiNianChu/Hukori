package com.hewei.hukori.screentools.inspire.imageeditor.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.ColorUtils
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.roundToInt

class BrushSizePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.RED
    }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 1.5f
        color = Color.WHITE
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = density * 9.5f
        isFakeBoldText = true
    }

    private var brushSizePx = density * 18f
    private var hollow = false
    private var surfaceColor = Color.WHITE

    fun setBrushPreview(sizePx: Float, color: Int, hollow: Boolean) {
        brushSizePx = sizePx
        fillPaint.color = color
        this.hollow = hollow
        invalidate()
    }

    fun setOutlineColor(color: Int) {
        outlinePaint.color = color
        invalidate()
    }

    fun setSurfaceColor(color: Int) {
        surfaceColor = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val contentWidth = width - paddingLeft - paddingRight
        val contentHeight = height - paddingTop - paddingBottom
        if (contentWidth <= 0 || contentHeight <= 0) return

        val showLabel = contentHeight >= density * 34f
        val labelSpace = if (showLabel) density * 12f else 0f
        val availH = (contentHeight - labelSpace).coerceAtLeast(density * 8f)
        val maxDiameter = (min(contentWidth.toFloat(), availH) - outlinePaint.strokeWidth * 2f).coerceAtLeast(4f)
        val minDiameter = (maxDiameter * 0.22f).coerceAtLeast(4f)
        // Logarithmic mapping from 6..120px so large sizes (72/96/120) stay visually distinct.
        val clamped = brushSizePx.coerceIn(6f, 120f)
        val ratio = ((ln(clamped.toDouble()) - ln(6.0)) / (ln(120.0) - ln(6.0))).toFloat().coerceIn(0f, 1f)
        val diameter = minDiameter + (maxDiameter - minDiameter) * ratio
        val radius = diameter / 2f
        val cx = paddingLeft + (contentWidth / 2f)
        val cy = paddingTop + (availH / 2f)

        if (!hollow) {
            canvas.drawCircle(cx, cy, radius, fillPaint)
        }
        canvas.drawCircle(cx, cy, radius, outlinePaint)

        if (showLabel) {
            labelPaint.color = if (ColorUtils.calculateLuminance(surfaceColor) > 0.5) Color.DKGRAY else Color.WHITE
            val baseline = paddingTop + contentHeight - density * 1.5f
            canvas.drawText(brushSizePx.roundToInt().toString(), cx, baseline, labelPaint)
        }
    }
}
