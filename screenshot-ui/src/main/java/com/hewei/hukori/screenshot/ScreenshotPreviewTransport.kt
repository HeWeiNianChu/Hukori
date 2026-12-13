package com.hewei.hukori.screenshot

import android.graphics.Bitmap
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import com.hewei.hukori.ipc.HukoriScreenshotThumbnail
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Only a bounded ARGB thumbnail crosses the feedback boundary. */
object ScreenshotPreviewTransport {
    const val MAX_WIDTH = 432
    const val MAX_HEIGHT = 672
    const val MAX_BYTES = MAX_WIDTH * MAX_HEIGHT * 4
    data class Preview(val memory: HukoriScreenshotThumbnail, val width: Int, val height: Int) : AutoCloseable {
        override fun close() = memory.close()
    }

    fun bytes(width: Int, height: Int): Int {
        require(width in 1..MAX_WIDTH && height in 1..MAX_HEIGHT) { "缩略图超过尺寸预算" }
        return width * height * 4
    }

    fun pack(bitmap: Bitmap, cacheDir: () -> File): Preview {
        val size = bytes(bitmap.width, bitmap.height)
        val pixels = IntArray(size / 4)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val memory = if (Build.VERSION.SDK_INT >= 27) Api27.pack(pixels, size)
            else packFile(cacheDir(), pixels, size)
        return Preview(memory, bitmap.width, bitmap.height)
    }

    fun requireSize(memory: HukoriScreenshotThumbnail, expected: Int) {
        val owner = memory.owner
        if (owner is ParcelFileDescriptor) {
            val fd = owner.fileDescriptor
            val stat = Os.fstat(fd)
            require(OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 0L && stat.st_size == expected.toLong())
        } else if (Build.VERSION.SDK_INT >= 27) {
            require(Api27.size(memory) == expected) { "缩略图缓冲区大小不匹配" }
        } else {
            error("当前系统仅支持文件描述符缩略图")
        }
    }

    /** Consumes the received owner even when dimensions, file type or decoding fail. */
    fun unpack(memory: HukoriScreenshotThumbnail, width: Int, height: Int): ManagedBitmap = memory.use {
        val size = bytes(width, height)
        requireSize(it, size)
        val pixels = IntArray(size / 4)
        val owner = it.owner
        if (owner is ParcelFileDescriptor) {
            val data = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val count = Os.pread(owner.fileDescriptor, data, offset, size - offset, offset.toLong())
                check(count > 0) { "缩略图数据不完整" }
                offset += count
            }
            ByteBuffer.wrap(data).order(ByteOrder.nativeOrder()).asIntBuffer().get(pixels)
        } else if (Build.VERSION.SDK_INT >= 27) {
            Api27.read(it, pixels)
        } else {
            error("当前系统仅支持文件描述符缩略图")
        }
        ManagedBitmap.from(Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888))
    }

    // API 26: unlink the empty private file before writing any pixels. Only the read-only FD
    // leaves this method. Kernel lifetime then follows the Binder descriptor owners.
    private fun packFile(directory: File, pixels: IntArray, size: Int): HukoriScreenshotThumbnail {
        val file = File.createTempFile("hukori-preview-", null, directory)
        var unlinked = false
        var reader: ParcelFileDescriptor? = null
        try {
            FileOutputStream(file).use { writer ->
                reader = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                Os.remove(file.path)
                unlinked = true
                val data = ByteArray(size)
                ByteBuffer.wrap(data).order(ByteOrder.nativeOrder()).asIntBuffer().put(pixels)
                writer.write(data)
            }
            return HukoriScreenshotThumbnail.take(checkNotNull(reader)).also { reader = null }
        } finally {
            try { reader?.close() } finally { if (!unlinked) Os.remove(file.path) }
        }
    }

    @RequiresApi(27)
    private object Api27 {
        fun pack(pixels: IntArray, size: Int): HukoriScreenshotThumbnail {
            val memory = SharedMemory.create("hukori-screenshot-preview", size)
            try {
                val buffer = memory.mapReadWrite()
                try { buffer.order(ByteOrder.nativeOrder()).asIntBuffer().put(pixels) }
                finally { SharedMemory.unmap(buffer) }
                check(memory.setProtect(OsConstants.PROT_READ)) { "无法将缩略图设为只读" }
                return HukoriScreenshotThumbnail.take(memory)
            } catch (t: Throwable) { memory.close(); throw t }
        }
        fun size(memory: HukoriScreenshotThumbnail) = (memory.owner as SharedMemory).size
        fun read(memory: HukoriScreenshotThumbnail, pixels: IntArray) {
            val buffer = (memory.owner as SharedMemory).mapReadOnly()
            try { buffer.order(ByteOrder.nativeOrder()).asIntBuffer().get(pixels) }
            finally { SharedMemory.unmap(buffer) }
        }
    }
}
