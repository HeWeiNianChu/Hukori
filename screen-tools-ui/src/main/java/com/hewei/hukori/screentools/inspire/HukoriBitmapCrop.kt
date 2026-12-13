package com.hewei.hukori.screentools.inspire

import android.graphics.Bitmap
import android.graphics.Rect
import com.hewei.hukori.model.ScreenToolImageLimits

/** Caller owns the result even when the requested rectangle is the whole source image. */
internal fun Bitmap.cropByRect(rect: Rect): Bitmap? {
    if (isRecycled || rect.left < 0 || rect.top < 0 || rect.right > width || rect.bottom > height || rect.isEmpty) return null
    ScreenToolImageLimits.bytes(rect.width(), rect.height())
    return useSoftwareBitmap { source ->
        val result = Bitmap.createBitmap(source, rect.left, rect.top, rect.width(), rect.height())
        if (result === source) source.copy(Bitmap.Config.ARGB_8888, false) else result
    }
}
