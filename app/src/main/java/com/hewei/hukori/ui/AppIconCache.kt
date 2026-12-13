package com.hewei.hukori.ui

// Adapted from Mishka AppIconCache.kt (Copyright YuKongA / Mishka contributors, GPL-3.0).
// Bounded in-memory LRU cache with 4-permit IO decoding, GPU HARDWARE bitmaps, and pre-wrapped ImageBitmap.

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal object AppIconCache {
    private class Entry(val image: ImageBitmap, val sizeKb: Int)

    private val maxMemoryKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt().coerceAtLeast(1024)
    private val cacheSizeKb = (maxMemoryKb / 8).coerceAtLeast(1024)
    private val loadSemaphore = Semaphore(4)

    private val lruCache = object : LruCache<String, Entry>(cacheSizeKb) {
        override fun sizeOf(key: String, value: Entry): Int = value.sizeKb
    }

    private fun cleanPackage(packageName: String): String {
        val at = packageName.indexOf('@')
        return if (at < 0) packageName else packageName.substring(0, at)
    }

    fun getFromCache(packageName: String): ImageBitmap? {
        val clean = cleanPackage(packageName)
        synchronized(lruCache) { return lruCache.get(clean)?.image }
    }

    suspend fun loadIcon(context: Context, packageName: String, sizePx: Int): ImageBitmap? {
        val clean = cleanPackage(packageName)
        if (clean.isBlank()) return null
        synchronized(lruCache) {
            lruCache.get(clean)?.let { return it.image }
        }
        return loadSemaphore.withPermit {
            synchronized(lruCache) {
                lruCache.get(clean)?.let { return@withPermit it.image }
            }
            withContext(Dispatchers.IO) {
                runCatching {
                    val drawable = context.packageManager.getApplicationIcon(clean)
                    val target = sizePx.coerceAtLeast(1)
                    val bitmap = drawable.toBitmap(width = target, height = target)
                    val cachedBitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        try {
                            bitmap.copy(Bitmap.Config.HARDWARE, false)?.also { bitmap.recycle() }
                                ?: bitmap.also { it.prepareToDraw() }
                        } catch (_: Exception) {
                            bitmap.also { it.prepareToDraw() }
                        }
                    } else {
                        bitmap.also { it.prepareToDraw() }
                    }
                    val entry = Entry(
                        image = cachedBitmap.asImageBitmap(),
                        sizeKb = (cachedBitmap.allocationByteCount / 1024).coerceAtLeast(1),
                    )
                    synchronized(lruCache) { lruCache.put(clean, entry) }
                    entry.image
                }.getOrNull()
            }
        }
    }
}
