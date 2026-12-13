package com.hewei.hukori.screenshot

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import com.hewei.hukori.model.ScreenshotMediaIndex
import com.hewei.hukori.model.ScreenshotUriLifetime
import java.io.File
import java.lang.reflect.Modifier
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A durable file and its indexing are separate outcomes. A timeout never retires a running call. */
internal class ScreenshotMediaIndexer @JvmOverloads constructor(
    private val handler: Handler,
    private val scan: ((Context, File) -> Uri?)? = prepareScan(),
    private val connectionFactory: (Context, MediaScannerConnection.MediaScannerConnectionClient) -> MediaScannerConnection =
        { context, client -> MediaScannerConnection(context, client) },
) : AutoCloseable {
    private val workers = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(32), { task ->
        Thread(task, "hukori-screenshot-index").apply {
            isDaemon = true
            uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
                android.util.Log.e("HukoriScreenshot", "Index worker failed", error)
            }
        }
    }).apply { allowCoreThreadTimeOut(true) }
    private val active = ConcurrentHashMap.newKeySet<Work>()
    private val publications = HashSet<Publication>()
    private val closed = AtomicBoolean()

    /** Reserve before creating a pending MediaStore row. Accepted bytes must always be published. */
    fun reservePublication(): Publication = synchronized(active) {
        check(Looper.myLooper() !== Looper.getMainLooper()) { "媒体发布须由保存线程预留" }
        check(!closed.get() && active.size + publications.size < 32) { "媒体发布队列已满，尚未创建图片文件" }
        Publication().also { publications.add(it) }
    }

    inner class Publication internal constructor() : AutoCloseable {
        fun publish(context: Context, output: ScreenshotWriter.Output, userId: Int,
            complete: (ScreenshotWriter.Output) -> Unit): AutoCloseable {
            check(Looper.myLooper() !== Looper.getMainLooper()) { "媒体发布须在保存线程提交" }
            require(output.publishUri != null)
            val work = Work(context, output, userId, complete)
            synchronized(active) {
                check(publications.remove(this)) { "媒体发布预留已释放或使用" }
                active.add(work)
            }
            // Closing the host stops new work, but cannot revoke an already reserved publication.
            work.start()
            return work
        }
        override fun close() = synchronized(active) {
            publications.remove(this)
            shutdownWhenDrained()
        }
    }

    fun index(context: Context, output: ScreenshotWriter.Output, userId: Int,
        complete: (ScreenshotWriter.Output) -> Unit): AutoCloseable {
        require(output.publishUri == null) { "MediaStore 发布需要写入前预留" }
        if (output.indexFile == null && output.publishUri == null) { complete(output); return AutoCloseable {} }
        val work = Work(context, output, userId, complete)
        val accepted = synchronized(active) {
            if (closed.get() || active.size + publications.size >= 32) false else { active.add(work); true }
        }
        if (accepted) work.start() else work.reject()
        return work
    }

    private inner class Work(private val context: Context,
        output: ScreenshotWriter.Output, private val userId: Int, complete: (ScreenshotWriter.Output) -> Unit) : AutoCloseable, Runnable {
        // Cleared at logical completion: a late scanner retains no bitmap, descriptor or request callback.
        private val response = AtomicReference<Pair<ScreenshotWriter.Output, (ScreenshotWriter.Output) -> Unit>?>(output to complete)
        private val mime = output.result.mimeType
        private val file = output.indexFile
        private val publishUri = output.publishUri
        @Volatile private var path = output.result.path
        private val stopping = AtomicBoolean()
        private val retired = AtomicBoolean()
        private val started = AtomicBoolean()
        private var connection: MediaScannerConnection? = null
        private var connecting = true
        private var connected = false
        private var scanning = false
        private var submitted = false
        private var callbackSeen = false
        private var disconnecting = false
        private val deadline = Runnable {
            finish(ScreenshotMediaIndex.UNKNOWN, null, "媒体索引未在截止前确认；文件已保存")
            if (publishUri == null && workers.remove(this)) retire() else stopLegacy()
        }

        fun start() {
            if (stopping.get() && publishUri == null) { retire(); return }
            if (!handler.postDelayed(deadline, 3000)) {
                if (publishUri == null) { reject(); return }
                finish(ScreenshotMediaIndex.UNKNOWN, null, "索引回调线程不可用；已写入图片继续发布")
            }
            try { workers.execute(this) } catch (_: Throwable) {
                if (publishUri == null) reject()
                else {
                    // A reserved publication arrives on the existing save worker. If executor
                    // startup fails, finish it there without another thread or another capture.
                    // execute() can fail after enqueueing; run's claim prevents duplicate writes.
                    workers.remove(this)
                    run()
                }
            }
        }

        fun reject() {
            finish(ScreenshotMediaIndex.FAILED, null, "媒体索引队列不可用；文件已保存")
            retire()
        }

        override fun run() {
            if (!started.compareAndSet(false, true)) return
            if (stopping.get() && publishUri == null) { retire(); return }
            if (publishUri != null) {
                try {
                    val publishing = requireNotNull(publishUri)
                    @Suppress("DEPRECATION")
                    path = runCatching { context.contentResolver.query(publishing, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    } }.getOrNull()
                    // Bytes were committed before enqueueing. Even a queued publication must
                    // finish after timeout/cancellation: pending rows can otherwise expire.
                    check(context.contentResolver.update(publishing, ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }, null, null) == 1) { "图库发布没有确认成功" }
                    finish(ScreenshotMediaIndex.INDEXED, publishing, "")
                } catch (error: Throwable) {
                    finish(ScreenshotMediaIndex.UNKNOWN, null, error.message ?: "图库发布状态未知；文件已保存")
                } finally { retire() }
            } else if (scan != null) {
                try {
                    val uri = scan.invoke(context, requireNotNull(file))
                    finish(if (uri == null) ScreenshotMediaIndex.FAILED else ScreenshotMediaIndex.INDEXED,
                        uri, if (uri == null) "媒体服务未收录此文件；文件已保存" else "")
                } catch (error: Throwable) {
                    finish(ScreenshotMediaIndex.FAILED, null, error.cause?.message ?: error.message ?: "媒体索引失败；文件已保存")
                } finally { retire() }
            } else connectLegacy()
        }

        private fun connectLegacy() {
            val client = object : MediaScannerConnection.MediaScannerConnectionClient {
                override fun onMediaScannerConnected() {
                    synchronized(this@Work) { connected = true }
                    startLegacyScan()
                }
                override fun onScanCompleted(path: String?, uri: Uri?) {
                    synchronized(this@Work) { callbackSeen = true }
                    finish(if (uri == null) ScreenshotMediaIndex.FAILED else ScreenshotMediaIndex.INDEXED,
                        uri, if (uri == null) "媒体服务未收录此文件；文件已保存" else "")
                    stopLegacy()
                }
            }
            try {
                val owned = connectionFactory(context, client)
                synchronized(this) { connection = owned }
                if (!stopping.get()) owned.connect()
            } catch (error: Throwable) {
                finish(ScreenshotMediaIndex.FAILED, null, error.message ?: "媒体索引连接失败；文件已保存")
            } finally {
                synchronized(this) { connecting = false }
                startLegacyScan()
                stopLegacy()
            }
        }

        private fun startLegacyScan() {
            val owned = synchronized(this) {
                if (connecting || !connected || submitted || stopping.get()) return
                connection?.also { scanning = true; submitted = true }
            } ?: return
            try { workers.execute {
                try {
                    if (!stopping.get()) owned.scanFile(requireNotNull(file).absolutePath, mime)
                    else synchronized(this) { submitted = false }
                } catch (error: Throwable) {
                    finish(ScreenshotMediaIndex.UNKNOWN, null, error.message ?: "索引提交结果未知；文件已保存")
                } finally {
                    synchronized(this) { scanning = false }
                    stopLegacy()
                }
            } } catch (_: Throwable) {
                synchronized(this) { scanning = false; submitted = false }
                finish(ScreenshotMediaIndex.FAILED, null, "媒体索引队列不可用；文件已保存")
                stopLegacy()
            }
        }

        private fun stopLegacy() {
            if (publishUri != null || scan != null || !stopping.get()) return
            val owned = synchronized(this) {
                // scanFile() may return while the platform worker still uses this connection.
                // Its real completion callback is the release boundary for every implementation;
                // neither SDK guesses nor private field inspection prove that worker has exited.
                if (connecting || scanning || disconnecting || (submitted && !callbackSeen)) return
                connection.also { if (it != null) disconnecting = true }
            }
            if (owned == null) {
                synchronized(this) { if (!submitted || callbackSeen) retire() }
                return
            }
            try { workers.execute {
                var released = false
                try { owned.disconnect(); released = true }
                catch (error: Throwable) {
                    android.util.Log.e("HukoriScreenshot", "Index connection cleanup failed; owner retained", error)
                } finally {
                    synchronized(this) {
                        disconnecting = false
                        if (released) connection = null
                        if (released && (!submitted || callbackSeen)) retire()
                    }
                }
            } } catch (error: Throwable) {
                synchronized(this) { disconnecting = false }
                android.util.Log.e("HukoriScreenshot", "Index cleanup queue unavailable; owner retained", error)
            }
        }

        private fun finish(state: ScreenshotMediaIndex, uri: Uri?, error: String) {
            stopping.set(true)
            handler.removeCallbacks(deadline)
            val pending = response.getAndSet(null) ?: return
            val media = uri?.buildUpon()?.encodedAuthority("$userId@${uri.encodedAuthority?.substringAfter('@')}")?.build()?.toString()
            val persistent = publishUri != null && state == ScreenshotMediaIndex.INDEXED && media != null
            val original = pending.first.result
            val output = pending.first.copy(indexFile = null, publishUri = null, result = original.copy(
                uri = if (persistent) requireNotNull(media) else original.uri,
                uriLifetime = if (persistent) ScreenshotUriLifetime.PERSISTENT else original.uriLifetime,
                path = path, mediaIndex = state, mediaUri = media ?: original.mediaUri, indexError = error))
            runCatching { pending.second(output) }.onFailure {
                android.util.Log.e("HukoriScreenshot", "Index result callback failed", it)
            }
        }

        override fun close() {
            finish(ScreenshotMediaIndex.UNKNOWN, null, "索引等待已取消；文件已保存")
            if (publishUri == null && workers.remove(this)) retire() else stopLegacy()
        }

        private fun retire() {
            if (!retired.compareAndSet(false, true)) return
            handler.removeCallbacks(deadline)
            synchronized(active) {
                active.remove(this)
                shutdownWhenDrained()
            }
        }
    }

    private fun shutdownWhenDrained() {
        if (closed.get() && active.isEmpty() && publications.isEmpty()) workers.shutdown()
    }
    fun isIdle() = synchronized(active) { active.isEmpty() && publications.isEmpty() } && workers.activeCount == 0 && workers.queue.isEmpty()
    override fun close() {
        val pending=synchronized(active) { closed.set(true);active.toList() }
        pending.forEach { it.close() }
        synchronized(active) { shutdownWhenDrained() }
    }
    fun awaitClosed(timeoutMillis: Long) = closed.get() &&
        workers.awaitTermination(timeoutMillis.coerceAtLeast(0), TimeUnit.MILLISECONDS) && isIdle()

    companion object {
        /** Q uses Context/File; R and later use ContentResolver/File. Both release the provider
         * after the real call returns. Only a missing contract permits the public connection route. */
        private fun prepareScan(): ((Context, File) -> Uri?)? {
            for (parameter in listOf(ContentResolver::class.java, Context::class.java)) {
                val method = runCatching { MediaStore::class.java.getMethod("scanFile", parameter, File::class.java) }
                    .getOrNull()?.takeIf { Modifier.isStatic(it.modifiers) && it.returnType == Uri::class.java } ?: continue
                return { context, file -> method.invoke(null,
                    if (parameter == Context::class.java) context else context.contentResolver, file.canonicalFile) as Uri? }
            }
            return null
        }
    }
}
