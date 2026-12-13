package com.hewei.hukori.screentools.inspire

import android.graphics.Bitmap
import android.os.Build
import com.hewei.hukori.screentools.lifecycle.HukoriResourceBudget
import com.hewei.hukori.screentools.lifecycle.HukoriSharedResource
import java.io.Closeable
import java.util.IdentityHashMap

/** GestureEVO reference-counted image, hardened for per-handle ownership and bounded retention. */
class ManagedBitmap private constructor(private val lease: HukoriSharedResource<Bitmap>) : Closeable {
    val bitmapOrNull: Bitmap? get() = lease.valueOrNull?.takeUnless { it.isRecycled }
    val isReleased: Boolean get() = lease.isReleased
    fun requireBitmap(): Bitmap = checkNotNull(bitmapOrNull) { "Bitmap owner has been released" }
    fun acquire(): ManagedBitmap? = lease.acquire()?.let(::ManagedBitmap)
    override fun close() = lease.close()

    companion object {
        // Process-local safety ceiling. Session admission and image dimensions are bounded too.
        private val budget = HukoriResourceBudget(128L * 1024 * 1024)
        private val owned = IdentityHashMap<Bitmap, Boolean>()
        val retainedBytes: Long get() = budget.retainedBytes
        /** Transfers a uniquely owned bitmap; callers sharing an image must use acquire(). */
        fun from(bitmap: Bitmap): ManagedBitmap {
            synchronized(owned) { check(!owned.containsKey(bitmap)) { "Bitmap is already owned; acquire its handle instead" }; owned[bitmap] = true }
            var reservation: AutoCloseable? = null
            try {
                require(!bitmap.isRecycled)
                reservation = budget.reserve(bitmap.allocationByteCount.toLong())
                val charge = reservation
                return ManagedBitmap(HukoriSharedResource.own(bitmap) { image ->
                    if (!image.isRecycled) image.recycle()
                    charge.close()
                    synchronized(owned) { owned.remove(image) }
                })
            } catch (failure: Throwable) {
                reservation?.close()
                synchronized(owned) { owned.remove(bitmap) }
                if (!bitmap.isRecycled) bitmap.recycle()
                throw failure
            }
        }
    }
}

inline fun <T> Bitmap.useSoftwareBitmap(block: (Bitmap) -> T): T {
    val needsSoftwareCopy =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            config == Bitmap.Config.HARDWARE || config == null
        } else {
            false
        }
    val temporaryBitmap: Bitmap? = if (needsSoftwareCopy) {
        try {
            copy(Bitmap.Config.ARGB_8888, false)
                ?: copy(Bitmap.Config.RGB_565, false)
        } catch (_: Throwable) {
            null
        }
    } else {
        null
    }
    val target = if (needsSoftwareCopy) checkNotNull(temporaryBitmap) { "Unable to allocate software bitmap" } else this
    return try {
        block(target)
    } finally {
        temporaryBitmap?.takeIf { !it.isRecycled }?.recycle()
    }
}
