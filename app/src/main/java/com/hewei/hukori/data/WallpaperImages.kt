package com.hewei.hukori.data

import android.content.Context
import android.graphics.*
import android.media.ExifInterface
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.WallpaperAction
import java.io.*
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max

/** All downloads, image validation, EXIF transforms and encoding run in the app process. */
class WallpaperImages(private val context: Context) : IHukoriWallpaperImages.Stub() {
    private fun worker(name: String, count: Int) = ThreadPoolExecutor(count, count, 30, TimeUnit.SECONDS, ArrayBlockingQueue(16), { work ->
        Thread(work, name).apply { isDaemon = true }
    }).apply { allowCoreThreadTimeOut(true) }
    private val workers = worker("hukori-wallpaper-image", 2)
    private val cancellations = worker("hukori-wallpaper-cancel", 1)
    private val deadlines = ScheduledThreadPoolExecutor(1) { work -> Thread(work, "hukori-wallpaper-deadline").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true; setKeepAliveTime(30, TimeUnit.SECONDS); allowCoreThreadTimeOut(true) }
    private val decode = java.util.concurrent.Semaphore(1) // aggregate bitmap memory remains within 64 MiB
    private val requests = ConcurrentHashMap<String, Request>()
    private val directory = File(context.cacheDir, "wallpaper-work").apply { check(isDirectory || mkdirs()) }
    private inner class Request(val id: String, val source: String, val input: ParcelFileDescriptor?, val width: Int, val height: Int,
        val callback: IHukoriWallpaperImageResult) : Runnable {
        val cancelled = AtomicBoolean()
        val delivered = AtomicBoolean()
        private val admission = Any()
        private val disposed = AtomicBoolean()
        private var queued = false
        val io = AtomicReference<AutoCloseable?>()
        @Volatile var runner: Thread? = null
        @Volatile var deadline: ScheduledFuture<*>? = null
        val expires = android.os.SystemClock.elapsedRealtime() + 30_000
        val died = android.os.IBinder.DeathRecipient { cancel("壁纸请求方已退出") }
        fun start() = synchronized(admission) {
            try {
                if(cancelled.get() || disposed.get()) { input?.close();dispose();return@synchronized }
                callback.asBinder().linkToDeath(died,0)
                if(cancelled.get()) { input?.close();dispose();return@synchronized }
                deadline=deadlines.schedule({ cancel("壁纸准备超过 30 秒") },30,TimeUnit.SECONDS)
                workers.execute(this);queued=true
            } catch(t:Throwable) { runCatching { input?.close() };dispose();throw t }
        }
        fun check() { if (cancelled.get() || Thread.currentThread().isInterrupted || android.os.SystemClock.elapsedRealtime() >= expires) throw CancellationException("壁纸准备已取消") }
        fun own(value: AutoCloseable) { io.set(value); if (cancelled.get()) { value.close(); throw CancellationException() } }
        fun cancel(message: String) {
            if (cancelled.compareAndSet(false, true)) {
                val removed = synchronized(admission) { runner?.interrupt();workers.remove(this) || !queued }
                if(removed) { runCatching { input?.close() };dispose() }
                else try { cancellations.execute {
                    runCatching { io.getAndSet(null)?.close() }
                } } catch (_: RejectedExecutionException) { /* work keeps its handles and closes on physical exit */ }
                finish(null, message)
            }
        }
        fun finish(file: File?, error: String) {
            if (!delivered.compareAndSet(false, true)) return
            try {
                val fd = file?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
                fd.use { callback.complete(it, error.take(512)) }
            } catch (_: Exception) { /* receiver death still releases our descriptor and files */ }
        }
        private fun dispose() {
            if(!disposed.compareAndSet(false,true))return
            deadline?.cancel(false); runCatching { callback.asBinder().unlinkToDeath(died, 0) }; requests.remove(id, this)
        }
        override fun run() {
            synchronized(admission) { runner = Thread.currentThread() }
            var original: File? = null; var prepared: File? = null
            try {
                check()
                val sourceFile = File.createTempFile("hukori-original-", ".image", directory).also { original = it }
                if (input != null) ParcelFileDescriptor.AutoCloseInputStream(input).use { stream -> copy(stream, sourceFile) }
                else if (WallpaperAction.isAsset(source)) ImageAssetStore.get(context).acquire(WallpaperAction.assetId(source)).use { lease -> lease.file.inputStream().use { copy(it, sourceFile) } }
                else if (source.startsWith("https://") || source.startsWith("http://")) download(sourceFile)
                else if (source.startsWith("content://")) {
                    val descriptor = requireNotNull(context.contentResolver.openFileDescriptor(Uri.parse(source), "r")) { "无法读取图片 URI" }
                    own(descriptor); ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { copy(it, sourceFile) }
                } else File(if (source.startsWith("file://")) URI(source).path else source).inputStream().use { copy(it, sourceFile) }
                io.set(null); check(); ImageAssetStore.validateImage(sourceFile)
                decode.acquire()
                try { check(); prepared = transform(sourceFile, width, height, ::check) } finally { decode.release() }
                check(); finish(prepared, "")
            } catch (t: Throwable) { finish(null, t.message ?: t.javaClass.simpleName) }
            finally {
                runCatching { io.getAndSet(null)?.close() }; runCatching { input?.close() }
                original?.delete(); prepared?.delete(); runner = null; Thread.interrupted(); dispose()
            }
        }
        private fun copy(input: InputStream, output: File) {
            own(input)
            output.outputStream().use { destination ->
                val bytes = ByteArray(32 * 1024); var count = 0L
                while (true) { check(); val n = input.read(bytes); if (n < 0) break; count += n; require(count <= WallpaperAction.MAX_BYTES) { "图片超过 16 MiB" }; destination.write(bytes, 0, n) }
                require(count > 0) { "图片为空" }
            }
        }
        private fun download(output: File) {
            var url = URI(source).toURL()
            repeat(6) { hop ->
                check(); require(url.protocol in setOf("http", "https") && url.userInfo == null) { "图片链接无效" }
                val connection = (url.openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false; connectTimeout = 15_000; readTimeout = 15_000
                    setRequestProperty("Accept", "image/*"); setRequestProperty("Accept-Encoding", "identity")
                }
                own(AutoCloseable { connection.disconnect() })
                try {
                    val code = connection.responseCode
                    if (code in listOf(301, 302, 303, 307, 308)) {
                        require(hop < 5) { "图片重定向超过 5 次" }
                        url = URI(url.toString()).resolve(requireNotNull(connection.getHeaderField("Location"))).toURL()
                    } else {
                        require(code in 200..299) { "图片下载失败：HTTP $code" }
                        require(connection.contentLengthLong <= WallpaperAction.MAX_BYTES) { "图片超过 16 MiB" }
                        connection.inputStream.use { input ->
                            // Cancellation closes both the body and its transport.
                            val combined = AutoCloseable { try { input.close() } finally { connection.disconnect() } }
                            own(combined)
                            output.outputStream().use { destination ->
                                val bytes = ByteArray(32 * 1024); var total = 0L
                                while (true) { check(); val n = input.read(bytes); if (n < 0) break; total += n; require(total <= WallpaperAction.MAX_BYTES) { "图片超过 16 MiB" }; destination.write(bytes, 0, n) }
                                require(total > 0) { "图片为空" }
                            }
                        }
                        return
                    }
                } finally { connection.disconnect(); io.set(null) }
            }
        }
    }
    override fun prepare(id: String, source: String, input: ParcelFileDescriptor?, width: Int, height: Int, callback: IHukoriWallpaperImageResult) {
        try {
        val uid = Binder.getCallingUid(); check(uid == Process.SYSTEM_UID || uid == Process.myUid())
        require(id.matches(Regex("[a-zA-Z0-9-]{1,80}")) && source.length in 1..8192)
        require(width in 1..WallpaperAction.MAX_SIDE && height in 1..WallpaperAction.MAX_SIDE && width.toLong() * height * 4 < WallpaperAction.BITMAP_BUDGET / 2) { "壁纸输出尺寸超过内存预算" }
        val request = Request(id, source, input, width, height, callback)
        synchronized(requests) { require(requests.size < 16); check(requests.putIfAbsent(id, request) == null) }
        request.start()
        } catch(t:Throwable) { runCatching { input?.close() };throw t }
    }
    override fun cancel(id: String) { check(Binder.getCallingUid() == Process.SYSTEM_UID || Binder.getCallingUid() == Process.myUid()); requests[id]?.cancel("壁纸准备已取消") }

    private fun transform(file: File, width: Int, height: Int, check: () -> Unit): File {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val orientation = runCatching { ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        val outputBytes = width.toLong() * height * 4
        var sample = 1
        while (((bounds.outWidth + sample - 1L) / sample) * ((bounds.outHeight + sample - 1L) / sample) * 4 + outputBytes > WallpaperAction.BITMAP_BUDGET) sample *= 2
        val bitmap = requireNotNull(BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888
        })) { "图片解码失败" }
        var output: Bitmap? = null
        val target = try { File.createTempFile("hukori-wallpaper-", ".png", directory) } catch(t:Throwable) { bitmap.recycle();throw t }
        try {
            check(); require(bitmap.allocationByteCount.toLong() + outputBytes <= WallpaperAction.BITMAP_BUDGET) { "图片解码超过内存预算" }
            output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val matrix = Matrix()
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.setRotate(90f); matrix.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.setRotate(-90f); matrix.postScale(-1f, 1f) }
                ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(-90f)
            }
            val rect = RectF(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
            matrix.mapRect(rect); matrix.postTranslate(-rect.left, -rect.top)
            val scale = max(width / rect.width(), height / rect.height())
            matrix.postScale(scale, scale); matrix.postTranslate((width - rect.width() * scale) / 2f, (height - rect.height() * scale) / 2f)
            Canvas(output).apply { drawColor(Color.BLACK); drawBitmap(bitmap, matrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)) }
            check()
            target.outputStream().use { out -> kotlin.check(output.compress(Bitmap.CompressFormat.PNG, 100, out)) { "壁纸编码失败" } }
            check(); require(target.length() <= WallpaperAction.MAX_BYTES) { "处理后的壁纸超过 16 MiB" }
            return target
        } catch (t: Throwable) { target.delete(); throw t }
        finally { output?.recycle(); bitmap.recycle() }
    }
}
