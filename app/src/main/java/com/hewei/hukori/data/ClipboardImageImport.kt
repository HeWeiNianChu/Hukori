package com.hewei.hukori.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import com.hewei.hukori.model.DeviceInteractions
import java.io.ByteArrayOutputStream

/** The node owns bounded inline data, so cancelling a draft leaves no file or persistable grant. */
object ClipboardImageImport {
    fun read(context: Context, uri: Uri): String {
        val bytes = requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            val output = ByteArrayOutputStream(); val buffer = ByteArray(32768)
            while(true) { val count = input.read(buffer); if(count < 0) break
                require(output.size() + count <= 16 * 1024 * 1024) { "选择的图片最多 16 MiB" }; output.write(buffer, 0, count) }
            output.toByteArray()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..16384 && bounds.outHeight in 1..16384 && bounds.outWidth.toLong() * bounds.outHeight <= 64L * 1024 * 1024) { "不支持此图片格式或尺寸" }
        val mime = requireNotNull(bounds.outMimeType).also { require(it.startsWith("image/")) }
        fun data(value: ByteArray, type: String) = "data:$type;base64," + Base64.encodeToString(value, Base64.NO_WRAP)
        if(bytes.size <= DeviceInteractions.MAX_IMAGE_BYTES) return data(bytes, mime)
        val options = BitmapFactory.Options().apply { inSampleSize = 1; while(maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 1024) inSampleSize *= 2 }
        var bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options))
        try {
            for(scale in listOf(1, 2, 4)) {
                if(scale > 1) {
                    val smaller = Bitmap.createScaledBitmap(bitmap, maxOf(1, bitmap.width / 2), maxOf(1, bitmap.height / 2), true)
                    if(smaller !== bitmap) bitmap.recycle(); bitmap = smaller
                }
                for(quality in listOf(90, 70, 50)) {
                    val output = ByteArrayOutputStream()
                    @Suppress("DEPRECATION") check(bitmap.compress(Bitmap.CompressFormat.WEBP, quality, output))
                    if(output.size() <= DeviceInteractions.MAX_IMAGE_BYTES) return data(output.toByteArray(), "image/webp")
                }
            }
            error("图片压缩后仍超过配置大小上限，请填写原文件路径")
        } finally { bitmap.recycle() }
    }
}
