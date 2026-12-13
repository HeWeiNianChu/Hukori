package com.hewei.hukori.screentools.worker

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.CancellationSignal
import com.hewei.hukori.screentools.inspire.ManagedBitmap
import java.io.File

/** Reads only the URI returned by the visible picker, before its Activity grant expires. */
internal object HukoriToolPickedImage {
    fun read(context: Context, uri: Uri, control: HukoriToolCancellation): ManagedBitmap {
        require(uri.scheme == "content" && uri.toString().length <= 8192)
        val directory = File(context.cacheDir, "hukori-screen-tools/picked").apply { check(isDirectory || mkdirs()) }
        val source = File.createTempFile("hukori-picked-", ".source", directory)
        val signal = CancellationSignal()
        var image: ManagedBitmap? = null
        var failure: Throwable? = null
        var attached = false
        try {
            control.attach(signal::cancel)
            attached = true
            control.ensureActive()
            requireNotNull(context.contentResolver.openAssetFileDescriptor(uri, "r", signal)).use { descriptor ->
                require(descriptor.length <= 64L * 1024 * 1024) { "所选图片超过读取预算" }
                descriptor.createInputStream().use { input -> source.outputStream().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        control.ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        total += size
                        require(total <= 64L * 1024 * 1024) { "所选图片超过读取预算" }
                        output.write(buffer, 0, size)
                    }
                } }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(source.path, bounds)
            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "无法识别所选图片" }
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1024) sample *= 2
            control.ensureActive()
            val bitmap = requireNotNull(BitmapFactory.decodeFile(source.path, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            })) { "无法读取所选图片" }
            image = ManagedBitmap.from(bitmap)
            control.ensureActive()
        } catch (error: Throwable) {
            failure = error
        } finally {
            if (attached) control.detach()
            try { check(!source.exists() || source.delete()) { "所选图片的中转文件未能清理：${source.name}" } }
            catch (cleanup: Throwable) { if (failure == null) failure = cleanup else failure.addSuppressed(cleanup) }
        }
        failure?.let { error ->
            try { image?.close() } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        }
        return requireNotNull(image)
    }
}
