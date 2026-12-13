package com.hewei.hukori.screentools.worker

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Process
import com.hewei.hukori.model.ScreenToolImageLimits
import com.hewei.hukori.model.ScreenToolWorkerProtocol
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.UUID

/** Opaque image identities. A session may discard its sources, never an exported or pinned file. */
internal class HukoriToolImageStore(private val context: Context) {
    private val directory get() = File(context.filesDir, "hukori-screen-tools/images")
    private val sources get() = File(context.cacheDir, "hukori-screen-tools/sources")
    private fun mkdir(directory: File): File = directory.apply { check(isDirectory || mkdirs()) { "无法创建工具图片目录" } }
    fun file(id: String): File = child(directory, id)
    private fun source(session: String, id: String): File {
        ScreenToolWorkerProtocol.validateId(session)
        return child(File(sources, session), id)
    }
    private fun child(parent: File, id: String): File {
        require(id.matches(HukoriToolRepository.IMAGE_ID)) { "无效屏幕工具图片标识" }
        val root = parent.canonicalFile
        return File(root, "$id.png").also { require(it.canonicalFile.parentFile == root) }
    }
    fun uri(id: String): Uri = Uri.Builder().scheme("content")
        // Explicit user identity matters when the URI is handed back to a system-UID window.
        .authority("${Process.myUid() / 100000}@${context.packageName}.screen-tools-images")
        .appendPath("images").appendPath(id).build()
    fun resolve(id: String, session: String): File = file(id).takeIf(File::isFile)
        ?: source(session, id).takeIf(File::isFile) ?: error("图片已释放或不属于当前会话")
    fun describe(id: String, session: String): JSONObject {
        val target = resolve(id, session)
        val dimensions = dimensions(target)
        val temporary = target != file(id)
        return JSONObject().put("imageId", id).put("uri", if (temporary) JSONObject.NULL else uri(id).toString())
            .put("width", dimensions.first).put("height", dimensions.second).put("mimeType", "image/png")
            .put("temporary", temporary).put("uriLifetime", if (temporary) "SESSION" else "PERSISTENT")
    }
    fun write(bitmap: Bitmap, ensureActive: () -> Unit, session: String, temporary: Boolean = false): JSONObject {
        ScreenToolImageLimits.bytes(bitmap.width, bitmap.height); ensureActive()
        val id = UUID.randomUUID().toString()
        val target = if (temporary) source(session, id) else file(id)
        mkdir(requireNotNull(target.parentFile))
        val partial = File(target.parentFile, ".$id.partial")
        val reservation = reserve()
        var published = false
        var failure: Throwable? = null
        try {
            FileOutputStream(partial).use { out ->
                val bounded = BoundedImageStream(out, ensureActive)
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bounded)) { "图片编码失败" }
                bounded.flush(); out.fd.sync()
            }
            ensureActive()
            check(partial.renameTo(target)) { "无法发布图片" }
            published = true
            return JSONObject().put("imageId", id).put("uri", if (temporary) JSONObject.NULL else uri(id).toString())
                .put("width", bitmap.width).put("height", bitmap.height).put("mimeType", "image/png")
                .put("temporary", temporary).put("uriLifetime", if (temporary) "SESSION" else "PERSISTENT")
        } catch (error: Throwable) { failure = error; throw error }
        finally {
            try {
                if (!published && partial.exists()) check(partial.delete()) { "无法清理未发布的自有图片：$id" }
            } catch (cleanup: Throwable) {
                if (failure == null) throw cleanup else if (failure !== cleanup) failure.addSuppressed(cleanup)
            } finally { reservation.close() }
        }
    }
    fun load(id: String, session: String, maxWidth: Int? = null, maxHeight: Int? = null): Bitmap {
        require((maxWidth == null) == (maxHeight == null))
        if (maxWidth != null) require(maxWidth in 1..4096 && maxHeight!! in 1..4096)
        val file = resolve(id, session)
        val (width, height) = dimensions(file)
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = 1
            if (maxWidth != null) {
                while (width / inSampleSize > maxWidth || height / inSampleSize > maxHeight!!) inSampleSize *= 2
            }
        }
        val bitmap = requireNotNull(BitmapFactory.decodeFile(file.path, options)) { "无法读取图片" }
        try { ScreenToolImageLimits.bytes(bitmap.width, bitmap.height); return bitmap }
        catch (error: Throwable) { bitmap.recycle(); throw error }
    }
    private fun dimensions(file: File): Pair<Int, Int> {
        require(file.isFile && file.length() in 1..MAX_IMAGE_BYTES) { "工具图片不存在或大小无效" }
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, info)
        ScreenToolImageLimits.bytes(info.outWidth, info.outHeight)
        return info.outWidth to info.outHeight
    }
    /** Only the Pin repository calls this for a dedicated copy owned by the pin being deleted. */
    fun deletePinCopy(id: String) { delete(file(id)) }
    /** A newly encoded icon that never reached the preferences write is still owned by that request. */
    fun discardUnpublishedIcon(id: String) { delete(file(id)) }
    fun discardSource(session: String, id: String) { delete(source(session, id)) }
    fun releaseSession(session: String) {
        ScreenToolWorkerProtocol.validateId(session)
        val directory = File(sources, session)
        if (!directory.exists()) return
        val root = directory.canonicalFile
        var failure: Throwable? = null
        for (file in directory.listFiles().orEmpty()) {
            try { require(file.canonicalFile.parentFile == root && file.isFile); delete(file) }
            catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error) }
        }
        if (failure == null) check(directory.delete()) { "无法释放工具会话目录" }
        failure?.let { throw it }
    }
    private fun delete(file: File) { if (file.exists()) check(file.delete()) { "无法删除自有工具图片" } }
    /** Reservations include concurrent encoders, rather than checking disk size before a race. */
    private fun reserve(): AutoCloseable = synchronized(quota) {
        val files = sequenceOf(directory, sources).flatMap { root -> if (root.exists()) root.walkTopDown().maxDepth(3).filter(File::isFile) else emptySequence() }
            .take(MAX_FILES + 1).toList()
        require(files.size + reservedFiles < MAX_FILES && files.sumOf(File::length) + reservedBytes + MAX_IMAGE_BYTES <= MAX_STORE_BYTES) { "工具图片存储已达到上限，请先整理 Pin 和导出图片" }
        reservedFiles++; reservedBytes += MAX_IMAGE_BYTES
        object : AutoCloseable {
            private var closed = false
            override fun close() = synchronized(quota) { if (!closed) { closed = true; reservedFiles--; reservedBytes -= MAX_IMAGE_BYTES } }
        }
    }
    private class BoundedImageStream(output: OutputStream, val active: () -> Unit) : FilterOutputStream(output) {
        private var bytes = 0L
        override fun write(value: Int) { active(); require(bytes < MAX_IMAGE_BYTES); out.write(value); bytes++ }
        override fun write(data: ByteArray, offset: Int, length: Int) {
            active(); require(length >= 0 && bytes + length <= MAX_IMAGE_BYTES) { "编码图片超过预算" }
            out.write(data, offset, length); bytes += length
        }
    }
    companion object {
        private const val MAX_IMAGE_BYTES = 64L * 1024 * 1024
        private const val MAX_STORE_BYTES = 512L * 1024 * 1024
        private const val MAX_FILES = 2000
        private val quota = Any()
        private var reservedBytes = 0L
        private var reservedFiles = 0
    }
}
