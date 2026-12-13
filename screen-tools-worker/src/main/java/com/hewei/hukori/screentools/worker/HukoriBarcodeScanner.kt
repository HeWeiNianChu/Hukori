package com.hewei.hukori.screentools.worker

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.*
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer

/** GestureEVO InspireHelperUtils.scanQRInternal's six-pass decoder, without UI/service globals. */
internal object HukoriBarcodeScanner {
    fun scan(bitmap: Bitmap, active: () -> Unit): Result? {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val normal = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        // RGBLuminanceSource owns a byte copy; reuse the temporary int array for the third pass.
        for (i in pixels.indices) {
            val color = pixels[i]
            val y = (.299 * Color.red(color) + .587 * Color.green(color) + .114 * Color.blue(color)).toInt()
            pixels[i] = Color.rgb(y, y, y)
        }
        val sources = listOf(normal, normal.invert(), RGBLuminanceSource(bitmap.width, bitmap.height, pixels))
        val hints = mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE, BarcodeFormat.EAN_13, BarcodeFormat.EAN_8, BarcodeFormat.CODE_128),
            DecodeHintType.TRY_HARDER to true, DecodeHintType.CHARACTER_SET to "UTF-8")
        val reader = MultiFormatReader()
        try {
            for (hybrid in listOf(true, false)) for (source in sources) {
                active()
                try { return reader.decode(BinaryBitmap(if (hybrid) HybridBinarizer(source) else GlobalHistogramBinarizer(source)), hints) }
                catch (_: NotFoundException) { /* Try the next original colour/binarizer candidate. */ }
                finally { reader.reset() }
            }
            return null
        } finally { reader.reset() }
    }
}
