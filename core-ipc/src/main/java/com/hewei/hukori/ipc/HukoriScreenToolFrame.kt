package com.hewei.hukori.ipc

import android.graphics.Bitmap
import android.os.BadParcelableException
import android.os.Parcel
import android.os.Parcelable
import com.hewei.hukori.model.ScreenToolImageLimits
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Full-resolution raw ARGB pixels, never inline Binder bytes or a screenshot thumbnail. */
class HukoriScreenToolFrame(val width: Int, val height: Int, val memory: HukoriScreenToolBuffer) : Parcelable, Closeable {
    init { require(memory.size == ScreenToolImageLimits.bytes(width, height)) }
    override fun describeContents() = Parcelable.CONTENTS_FILE_DESCRIPTOR
    override fun writeToParcel(parcel: Parcel, flags: Int) {
        parcel.writeInt(width); parcel.writeInt(height); memory.writeToParcel(parcel, 0)
    }
    override fun close() = memory.close()
    /** Same ownership contract for in-process and remote Binder calls. No pixel copying. */
    fun duplicate(): HukoriScreenToolFrame {
        val parcel = Parcel.obtain()
        return try { writeToParcel(parcel, 0); parcel.setDataPosition(0); CREATOR.createFromParcel(parcel) }
        finally { parcel.recycle() }
    }
    fun write(bitmap: Bitmap) {
        require(bitmap.width == width && bitmap.height == height && !bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE)
        val rows = maxOf(1, 65536 / width)
        val pixels = IntArray(width * minOf(rows, height))
        val bytes = ByteArray(pixels.size * 4)
        memory.write { target ->
            var y = 0
            while (y < height) {
                val n = minOf(rows, height - y); val units = n * width
                bitmap.getPixels(pixels, 0, width, 0, y, width, n)
                ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asIntBuffer().put(pixels, 0, units)
                target.at(y * width * 4, bytes, units * 4)
                y += n
            }
        }
        memory.seal()
    }
    fun decode(): Bitmap {
        var bitmap: Bitmap? = null
        try {
            return memory.read { source ->
                bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                val rows = maxOf(1, 65536 / width)
                val pixels = IntArray(width * minOf(rows, height)); val bytes = ByteArray(pixels.size * 4)
                var y = 0
                while (y < height) {
                    val n = minOf(rows, height - y); val units = n * width
                    source.at(y * width * 4, bytes, units * 4)
                    ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asIntBuffer().get(pixels, 0, units)
                    requireNotNull(bitmap).setPixels(pixels, 0, width, 0, y, width, n)
                    y += n
                }
                requireNotNull(bitmap).also { bitmap = null }
            }
        } finally { bitmap?.recycle() }
    }
    companion object {
        /** On API26 a system producer requests allocateImage from the app worker and calls write(). */
        fun pack(bitmap: Bitmap, privateDirectory: () -> File): HukoriScreenToolFrame {
            val memory = HukoriScreenToolBuffer.allocate(ScreenToolImageLimits.bytes(bitmap.width, bitmap.height), privateDirectory)
            val result = HukoriScreenToolFrame(bitmap.width, bitmap.height, memory)
            try { result.write(bitmap); return result }
            catch (error: Throwable) { try { result.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }; throw error }
        }
        @JvmField val CREATOR = object : Parcelable.Creator<HukoriScreenToolFrame> {
            override fun createFromParcel(parcel: Parcel): HukoriScreenToolFrame {
                val width = parcel.readInt(); val height = parcel.readInt()
                val memory = HukoriScreenToolBuffer.CREATOR.createFromParcel(parcel)
                try { return HukoriScreenToolFrame(width, height, memory) }
                catch (error: Throwable) {
                    try { memory.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
                    throw BadParcelableException("无效工具图像").apply { initCause(error) }
                }
            }
            override fun newArray(size: Int) = arrayOfNulls<HukoriScreenToolFrame>(size)
        }
    }
}
