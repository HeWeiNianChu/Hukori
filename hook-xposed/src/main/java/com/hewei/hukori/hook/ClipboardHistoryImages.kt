package com.hewei.hukori.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.hewei.hukori.model.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/** Called only on the bounded capture/media worker. No third-party URI is retained as an image. */
internal class ClipboardHistoryImages(private val context: Context, private val directory: File) {
    data class Imported(val name: String, val width: Int, val height: Int, val bytes: Long, val mimeType: String) {
        fun metadata() = GlobalClipboardImage(name, width, height, bytes, mimeType)
    }
    private fun file(name: String, thumbnail: Boolean = false): File {
        require(name.matches(Regex("[0-9a-f]{64}")))
        return File(directory, name + if (thumbnail) ".thumb" else ".image")
    }
    fun import(source: String): Imported {
        val input = when {
            source.startsWith("data:image/") -> {
                require(source.length <= DeviceInteractions.MAX_IMAGE_TEXT && source.substringBefore(',').endsWith(";base64"))
                android.util.Base64.decode(source.substringAfter(','), android.util.Base64.DEFAULT).inputStream()
            }
            source.startsWith("content://") -> requireNotNull(context.contentResolver.openInputStream(Uri.parse(source)))
            else -> File(if (source.startsWith("file://")) requireNotNull(Uri.parse(source).path) else source).inputStream()
        }
        val data = input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var count = stream.read(buffer)
            while (count >= 0) {
                require(output.size() + count <= 16 * 1024 * 1024) { "图片源超过 16 MiB" }
                output.write(buffer, 0, count)
                count = stream.read(buffer)
            }
            output.toByteArray()
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        require(bounds.outWidth in 1..65536 && bounds.outHeight in 1..65536) { "无法读取图片尺寸" }
        val originalMime = requireNotNull(bounds.outMimeType) { "无法读取图片格式" }
        require(originalMime.startsWith("image/")) { "不支持的图片格式" }
        var sample = 1
        while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048) sample *= 2
        val bitmap = requireNotNull(BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample }))
        try {
            // Retained originals must satisfy the same bounds as the grant provider.
            val retainOriginal = data.size <= GlobalClipboardLimits.IMAGE_BYTES &&
                bounds.outWidth <= 16384 && bounds.outHeight <= 16384 &&
                bounds.outWidth.toLong() * bounds.outHeight <= 64L * 1024 * 1024
            val encoded = if (retainOriginal) data else ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it))
                it.toByteArray().also { bytes -> require(bytes.size <= GlobalClipboardLimits.IMAGE_BYTES) { "图片压缩后仍超过 2 MiB" } }
            }
            val name = MessageDigest.getInstance("SHA-256").digest(encoded).joinToString("") { "%02x".format(it.toInt() and 255) }
            check(directory.isDirectory || directory.mkdirs())
            val scale = minOf(1.0, 160.0 / maxOf(bitmap.width, bitmap.height))
            val thumbnail = Bitmap.createScaledBitmap(bitmap, maxOf(1, (bitmap.width * scale).toInt()), maxOf(1, (bitmap.height * scale).toInt()), true)
            val thumb: ByteArray
            try {
                thumb = ByteArrayOutputStream().use { check(thumbnail.compress(Bitmap.CompressFormat.PNG, 100, it)); it.toByteArray() }
                val original = file(name)
                val preview = file(name, true)
                val hadOriginal = original.isFile
                val hadPreview = preview.isFile
                try {
                    atomic(original, encoded)
                    atomic(preview, thumb)
                } catch (failure: Throwable) {
                    // Preserve shared files from an earlier import; remove only this attempt's files.
                    if (!hadOriginal && original.exists() && !original.delete())
                        failure.addSuppressed(IllegalStateException("clipboard_image_cleanup_failed"))
                    if (!hadPreview && preview.exists() && !preview.delete())
                        failure.addSuppressed(IllegalStateException("clipboard_thumbnail_cleanup_failed"))
                    throw failure
                }
            } finally { if (thumbnail !== bitmap) thumbnail.recycle() }
            return Imported(name, if (encoded === data) bounds.outWidth else bitmap.width,
                if (encoded === data) bounds.outHeight else bitmap.height, encoded.size.toLong() + thumb.size, if (encoded === data) originalMime else "image/jpeg")
        } finally { bitmap.recycle() }
    }
    private fun atomic(target: File, data: ByteArray) {
        if (target.isFile) return
        val temporary = File.createTempFile("hukori-image-", ".tmp", directory)
        try {
            temporary.outputStream().use { it.write(data); it.fd.sync() }
            check(temporary.renameTo(target))
        } finally { temporary.delete() }
    }
    fun path(name: String): String = file(name).absolutePath
    fun open(name: String, thumbnail: Boolean) = ParcelFileDescriptor.open(file(name, thumbnail), ParcelFileDescriptor.MODE_READ_ONLY)
    fun collect(retained: Set<String>) {
        directory.listFiles()?.filter { it.isFile && ((it.extension == "image" || it.extension == "thumb") && it.nameWithoutExtension !in retained || it.name.startsWith("hukori-image-") && it.extension == "tmp") }
            ?.forEach { check(it.delete()) { "clipboard_image_cleanup_failed" } }
    }
}
