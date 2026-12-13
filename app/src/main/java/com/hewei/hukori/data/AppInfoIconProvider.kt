package com.hewei.hukori.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.OpenableColumns
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.util.UUID

/** Optional app-info icons, separate from clipboard/Pin/execution images. Management is SYSTEM_UID-only. */
class AppInfoIconProvider : ContentProvider() {
    private val lock = Any()
    private val authority get() = "${requireNotNull(context).packageName}.app-info-icons"
    private val directory get() = File(requireNotNull(context).cacheDir, "hukori-app-info-icons").apply { check(isDirectory || mkdirs()) }
    private fun file(id: String): File {
        require(id.matches(Regex("[0-9a-f]{64}"))) { "无效图标标识" }
        return File(directory, id)
    }
    private fun file(uri: Uri): File {
        require(uri.authority == authority && uri.pathSegments.size == 1) { "无效图标地址" }
        return file(requireNotNull(uri.lastPathSegment))
    }
    private fun uri(id: String) = Uri.Builder().scheme("content").authority(authority).appendPath(id).build()
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(Binder.getCallingUid() == Process.SYSTEM_UID) { "仅系统运行时可管理图标" }
        val identity = Binder.clearCallingIdentity()
        try { return synchronized(lock) {
            val id = requireNotNull(arg); val target = file(id)
            when(method) {
                "lookup" -> if(target.isFile) { target.setLastModified(System.currentTimeMillis()); Bundle().apply { putString("uri", uri(id).toString()) } } else Bundle.EMPTY
                "render" -> {
                    val expected = requireNotNull(extras)
                    val pkg = requireNotNull(expected.getString("packageName"))
                    require(pkg.length <= 255 && expected.getInt("uid", -1) / 100000 == Process.myUid() / 100000) { "图标用户不匹配" }
                    @Suppress("DEPRECATION") val info = requireNotNull(context).packageManager.getPackageInfo(pkg, 0)
                    val app = requireNotNull(info.applicationInfo)
                    check(app.uid == expected.getInt("uid", -1) && info.lastUpdateTime == expected.getLong("lastUpdateTime", -1)) { "图标应用在读取期间发生变化" }
                    if(target.isFile) return@synchronized Bundle().apply { putString("uri", uri(id).toString()) }
                    val image = Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888)
                    val bytes = try {
                        val drawable = app.loadIcon(requireNotNull(context).packageManager)
                        drawable.setBounds(0, 0, image.width, image.height); drawable.draw(Canvas(image))
                        ByteArrayOutputStream().use { output -> check(image.compress(Bitmap.CompressFormat.PNG, 100, output)); output.toByteArray() }
                    } finally { image.recycle() }
                    require(bytes.size in 1..512 * 1024) { "图标超过预算" }
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    require(bounds.outMimeType == "image/png" && bounds.outWidth in 1..256 && bounds.outHeight in 1..256) { "只支持有界 PNG 图标" }
                    if(!target.isFile) {
                        val temp = File(directory, ".hukori-${UUID.randomUUID()}")
                        try { temp.outputStream().use { it.write(bytes) }; check(temp.renameTo(target)) { "图标发布失败" } }
                        finally { if(temp.exists()) check(temp.delete()) { "图标临时文件清理失败" } }
                    }
                    target.setLastModified(System.currentTimeMillis())
                    val files = directory.listFiles().orEmpty().filter { it.name.matches(Regex("[0-9a-f]{64}")) }.sortedBy { it.lastModified() }
                    var count = files.size; var total = files.sumOf { it.length() }
                    for(old in files) {
                        if(count <= 128 && total <= 16L * 1024 * 1024) break
                        if(old == target) continue
                        val size = old.length()
                        requireNotNull(context).revokeUriPermission(uri(old.name), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        check(old.delete()) { "图标缓存回收失败" }; count--; total -= size
                    }
                    Bundle().apply { putString("uri", uri(id).toString()) }
                }
                else -> error("未知图标管理操作")
            }
        } } finally { Binder.restoreCallingIdentity(identity) }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = synchronized(lock) {
        require(mode == "r") { "图标只允许读取" }
        val image = file(uri)
        if(!image.isFile) throw FileNotFoundException("图标缓存已回收，请重新获取 App 信息")
        ParcelFileDescriptor.open(image, ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri: Uri): String { file(uri); return "image/png" }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor = synchronized(lock) {
        val image = file(uri)
        if(!image.isFile) throw FileNotFoundException("图标缓存已回收")
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        MatrixCursor(columns).apply { addRow(columns.map { when(it) { OpenableColumns.DISPLAY_NAME -> "app-icon.png"; OpenableColumns.SIZE -> image.length(); else -> null } }) }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = error("只读图标")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("只读图标")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("只读图标")
}
