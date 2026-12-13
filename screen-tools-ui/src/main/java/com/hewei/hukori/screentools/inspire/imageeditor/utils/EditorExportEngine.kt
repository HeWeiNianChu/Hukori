package com.hewei.hukori.screentools.inspire.imageeditor.utils

import androidx.core.graphics.createBitmap

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import com.hewei.hukori.model.ScreenToolImageLimits
import com.hewei.hukori.screentools.inspire.imageeditor.state.HukoriEditorLimits
import com.hewei.hukori.screentools.inspire.imageeditor.model.EditAction
import com.hewei.hukori.screentools.inspire.useSoftwareBitmap
import kotlin.math.max
import kotlin.math.roundToInt

import android.util.Log

object EditorExportEngine {

    private const val TAG = "EditorExportEngine"

    fun exportBitmap(
        sourceBitmap: Bitmap,
        actions: List<EditAction>,
        scaleFactor: Float,
        onFailure: (Throwable) -> Unit = { Log.e(TAG, "Failed to export bitmap", it) },
    ): Bitmap? {
        if (sourceBitmap.isRecycled) return null
        require(scaleFactor.isFinite() && scaleFactor in .1f..4f)
        HukoriEditorLimits().check(actions, emptyList())
        return try {
            sourceBitmap.useSoftwareBitmap { safeBitmap ->
                if (safeBitmap.isRecycled) return@useSoftwareBitmap null
                val outputScale = scaleFactor.coerceAtLeast(0.1f)
                val outWidth = max(1, (safeBitmap.width * outputScale).roundToInt())
                val outHeight = max(1, (safeBitmap.height * outputScale).roundToInt())
                ScreenToolImageLimits.bytes(outWidth, outHeight)
                val output = createBitmap(outWidth, outHeight, Bitmap.Config.ARGB_8888)
                var mosaicBitmap: Bitmap? = null
                var completed = false
                try {
                    if (actions.any { it is EditAction.Mosaic }) mosaicBitmap = EditorRenderUtils.generateMosaicBitmap(safeBitmap)
                    val canvas = Canvas(output)
                    canvas.scale(outputScale, outputScale)
                    canvas.drawBitmap(safeBitmap, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
                    val layerId = canvas.saveLayer(
                        0f,
                        0f,
                        safeBitmap.width.toFloat(),
                        safeBitmap.height.toFloat(),
                        null,
                    )
                    actions.forEach { action ->
                        EditorRenderUtils.drawAction(canvas, action, mosaicBitmap)
                    }
                    canvas.restoreToCount(layerId)
                    completed = true
                    output
                } finally {
                    mosaicBitmap?.takeUnless { it.isRecycled }?.recycle()
                    if (!completed && !output.isRecycled) output.recycle()
                }
            }
        } catch (t: Throwable) {
            onFailure(t)
            null
        }
    }
}
