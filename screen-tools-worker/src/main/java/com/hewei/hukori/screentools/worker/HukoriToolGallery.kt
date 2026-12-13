package com.hewei.hukori.screentools.worker

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.MediaStore
import org.json.JSONObject
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.UUID

/** Port of GalleryImageManager's persistent / five-minute save, with a durable ownership receipt. */
internal class HukoriToolGallery(private val context: Context, private val repository: HukoriToolRepository) {
    fun save(bitmap: Bitmap, deleteAfterMinutes: Int, active: () -> Unit): JSONObject {
        val id = UUID.randomUUID().toString()
        return HukoriToolItemLocks.withItem("export:$id") { saveOwned(id, bitmap, deleteAfterMinutes, active) }
    }
    private fun saveOwned(id: String, bitmap: Bitmap, deleteAfterMinutes: Int, active: () -> Unit): JSONObject {
        require(deleteAfterMinutes in setOf(0, 5)) { "临时图片仅支持原版五分钟选项" }
        if (Build.VERSION.SDK_INT < 29) check(context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
            "Android 8 / 9 保存到图库需要先在应弦授予存储权限；编辑、复制与 Pin 不受此权限影响"
        }
        if (deleteAfterMinutes > 0) require(repository.expiringExports().size < 128) { "临时图库图片数量已达到上限" }
        active()
        val name = "Hukori_${System.currentTimeMillis()}_$id.jpg"
        var deleteAt = if (deleteAfterMinutes == 0) 0L else System.currentTimeMillis() + deleteAfterMinutes * 60_000L
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name); put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Hukori"); put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)) { "无法创建图库图片" }
        var recorded = false
        try {
            repository.recordExport(id, uri.toString(), name, deleteAt); recorded = true
            requireNotNull(resolver.openOutputStream(uri)).use { output ->
                val guarded = ImageOutput(output, active)
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, guarded)) { "图库图片编码失败" }
                guarded.flush()
            }
            active()
            deleteAt = if (deleteAfterMinutes == 0) 0L else System.currentTimeMillis() + deleteAfterMinutes * 60_000L
            repository.exportWritten(id, deleteAt)
            if (Build.VERSION.SDK_INT >= 29) check(resolver.update(uri,
                ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) > 0) { "图库未确认发布图片" }
            if (deleteAt > 0) schedule(id, deleteAt)
            return JSONObject().put("exportId", id).put("uri", forUser(uri).toString()).put("width", bitmap.width).put("height", bitmap.height)
                .put("mimeType", "image/jpeg").put("temporary", deleteAt > 0).put("deleteAt", if (deleteAt > 0) deleteAt else JSONObject.NULL)
                .put("uriLifetime", if (deleteAt > 0) "FIVE_MINUTE_BEST_EFFORT" else "PERSISTENT")
        } catch (error: Throwable) {
            try {
                // This exact row was created above; never accept a caller-supplied deletion URI.
                resolver.delete(uri, null, null)
                if (recorded) repository.forgetExport(id)
            } catch (cleanup: Throwable) { if (cleanup !== error) error.addSuppressed(cleanup) }
            throw error
        }
    }
    private fun forUser(uri: Uri): Uri = if (uri.authority?.contains('@') == true) uri else uri.buildUpon()
        .authority("${Process.myUid() / 100000}@${uri.authority}").build()
    private fun schedule(id: String, time: Long) {
        val intent = Intent(context, HukoriPinReminderReceiver::class.java).apply {
            action = ACTION_EXPIRE; data = Uri.Builder().scheme("hukori-image").authority("expire").appendPath(id).build()
            putExtra("exportId", id); putExtra("deleteAt", time)
        }
        val token = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        requireNotNull(context.getSystemService(AlarmManager::class.java)).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, time, token)
    }
    fun restore() {
        var failure: Throwable? = null
        repository.expiringExports().forEach { item ->
            try { HukoriToolItemLocks.withItem("export:${item.getString("id")}") {
                val current = repository.export(item.getString("id"))
                if (current != null && current.getLong("deleteAt") > 0 && current.getString("state") == "WRITTEN")
                    schedule(current.getString("id"), current.getLong("deleteAt"))
            } } catch (error: Throwable) { if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error) }
        }
        failure?.let { throw it }
    }
    fun expire(id: String, expected: Long) = HukoriToolItemLocks.withItem("export:$id") { expireOwned(id, expected) }
    private fun expireOwned(id: String, expected: Long) {
        val item = repository.export(id) ?: return
        if (expected <= 0 || item.getLong("deleteAt") != expected || item.getString("state") != "WRITTEN") return
        val uri = Uri.parse(item.getString("uri"))
        val columns = arrayOf(MediaStore.Images.Media.DISPLAY_NAME) + if (Build.VERSION.SDK_INT >= 29) arrayOf(MediaStore.MediaColumns.OWNER_PACKAGE_NAME) else emptyArray()
        val resolver = context.contentResolver
        val exists = resolver.query(uri, columns, null, null, null)?.use { c ->
            if (!c.moveToFirst()) false else {
                check(c.getString(0) == item.getString("displayName")) { "临时图片身份已变化，不执行删除" }
                if (Build.VERSION.SDK_INT >= 29) check(c.getString(1) == context.packageName) { "临时图片不再属于应弦，不执行删除" }
                true
            }
        } ?: error("无法核对临时图片身份")
        if (exists) check(resolver.delete(uri, null, null) > 0) { "图库未确认删除自有临时图片" }
        repository.forgetExport(id)
    }
    private class ImageOutput(output: OutputStream, private val active: () -> Unit) : FilterOutputStream(output) {
        private var bytes = 0L
        override fun write(value: Int) { active(); require(bytes < 64L*1024*1024); out.write(value); bytes++ }
        override fun write(value: ByteArray, offset: Int, length: Int) {
            active(); require(length >= 0 && bytes + length <= 64L*1024*1024) { "图库编码图片超过预算" }
            out.write(value, offset, length); bytes += length
        }
    }
    companion object { const val ACTION_EXPIRE = "com.hewei.hukori.screen_tools.IMAGE_EXPIRE" }
}
