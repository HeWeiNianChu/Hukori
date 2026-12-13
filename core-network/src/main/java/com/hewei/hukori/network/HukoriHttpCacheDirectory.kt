package com.hewei.hukori.network

import java.io.Closeable
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Bounded persistent disk cache, exclusively owned by one actual transport generation.
 * Profile eviction closes its Cache before release; crash leftovers are trimmed on admission.
 * No timer, global cleanup, or directory outside this app-owned cache root is touched. */
internal class HukoriHttpCacheDirectory(private val directory: File) : Closeable {
    private val channel: FileChannel
    private val lock: java.nio.channels.FileLock
    private val held = HashSet<String>()
    private var closed = false
    init {
        Files.createDirectories(directory.toPath())
        channel = FileChannel.open(File(directory, ".hukori-owner.lock").toPath(),
            StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        lock = try {
            channel.tryLock() ?: throw HukoriNetworkException("CACHE_IN_USE", "HTTP 缓存仍由旧网络后端使用")
        } catch (error: Throwable) {
            channel.close()
            if (error is OverlappingFileLockException) throw HukoriNetworkException("CACHE_IN_USE", "HTTP 缓存仍由旧网络后端使用")
            throw error
        }
    }
    @Synchronized fun reserve(key: String): File {
        check(!closed && key !in held)
        require(KEY.matches(key))
        val known = ArrayList<Path>()
        Files.newDirectoryStream(directory.toPath()).use { children ->
            for (child in children) if (KEY.matches(child.fileName.toString())) {
                require(Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) { "HTTP 缓存目录身份无效" }
                require(known.size < 512) { "HTTP 缓存目录数量超过恢复预算" }
                known.add(child)
            }
        }
        val target = File(directory, key)
        val count = known.size + if (known.any { it.fileName.toString() == key }) 0 else 1
        val evict = (count - MAX_DIRECTORIES).coerceAtLeast(0)
        val candidates = known.filter { it.fileName.toString() !in held && it.fileName.toString() != key }
            .sortedBy { Files.getLastModifiedTime(it, LinkOption.NOFOLLOW_LINKS).toMillis() }
        if (evict > candidates.size) throw HukoriNetworkException("CACHE_CAPACITY", "HTTP 缓存目录仍在使用，未删除在途缓存")
        candidates.take(evict).forEach(::removeCache)
        Files.createDirectories(target.toPath())
        // Approximate LRU metadata only: failure to touch never invalidates an HTTP result.
        target.setLastModified(System.currentTimeMillis())
        held.add(key)
        return target
    }
    @Synchronized fun release(key: String) { check(held.remove(key)) }
    @Synchronized override fun close() {
        if (closed) return
        check(held.isEmpty()) { "HTTP 缓存仍有未关闭的借用者" }
        try { lock.release() } finally { channel.close() }
        closed = true
    }
    private fun removeCache(path: Path) {
        // OkHttp DiskLruCache is flat. Refuse unexpected nested directories; never follow links.
        Files.newDirectoryStream(path).use { files ->
            for (file in files) {
                require(!Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) { "HTTP 缓存含未知嵌套目录" }
                Files.delete(file)
            }
        }
        Files.delete(path)
    }
    companion object {
        const val MAX_DIRECTORIES = 8
        private val KEY = Regex("[0-9a-f]{64}")
    }
}
