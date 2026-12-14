package com.hewei.hukori.data

import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID

/** Read-only URI grants; import/publication/removal are callable only by the system runtime. */
class ClipboardImageProvider : ContentProvider() {
    private val lock = Any()
    private val directory get() = File(requireNotNull(context).filesDir, "clipboard-images").apply { check(isDirectory || mkdirs()) }
    private val authority get() = "${requireNotNull(context).packageName}.clipboard-images"
    private fun file(uri: Uri): File {
        require(uri.authority == authority && uri.pathSegments.size == 1 && uri.lastPathSegment!!.matches(Regex("[a-f0-9-]{36}"))) { "图片地址无效" }
        return File(directory, uri.lastPathSegment!!)
    }
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(Binder.getCallingUid() == Process.SYSTEM_UID) { "仅系统运行时可管理剪贴板图片" }
        val identity = Binder.clearCallingIdentity()
        try { return synchronized(lock) {
            when(method) {
                "import" -> {
                    val occupied = directory.listFiles().orEmpty().sumOf { it.length() }
                    check(occupied < 64L * 1024 * 1024) { "剪贴板图片存储已满" }
                    val id = UUID.randomUUID().toString(); val target = File(directory, id)
                    try {
                        val data = extras?.getByteArray("data")
                        @Suppress("DEPRECATION") val descriptor = extras?.getParcelable<ParcelFileDescriptor>("fd")
                        require((data == null) != (descriptor == null)) { "需要一份图片内容" }
                        val source = if(data != null) data.inputStream() else ParcelFileDescriptor.AutoCloseInputStream(requireNotNull(descriptor))
                        source.use { input -> target.outputStream().use { output ->
                            val buffer = ByteArray(32768); var total = 0L
                            while(true) {
                                val count = input.read(buffer); if(count < 0) break
                                total += count; require(total <= 16L * 1024 * 1024 && occupied + total <= 64L * 1024 * 1024) { "图片最多 16 MiB" }; output.write(buffer, 0, count)
                            }
                        } }
                        val mime = imageType(target)
                        Bundle().apply { putString("uri", Uri.Builder().scheme("content").authority(authority).appendPath(id).build().toString()); putString("mimeType", mime) }
                    } catch(t: Throwable) { target.delete(); throw t }
                }
                "publish" -> {
                    val uri = Uri.parse(requireNotNull(arg)); val mime = imageType(file(uri))
                    @Suppress("DEPRECATION")
                    val clip = extras?.getParcelable<ClipData>("clip")
                        ?: ClipData(extras?.getString("label").orEmpty(), arrayOf(mime), ClipData.Item(uri))
                    require(clip.itemCount in 1..64 && clip.description.mimeTypeCount <= 64)
                    var imageCount = 0
                    var includesPrimary = false
                    for (index in 0 until clip.itemCount) clip.getItemAt(index).uri?.let { image ->
                        if (image == uri) includesPrimary = true
                        if (image.scheme == "content" && image.authority == authority) {
                            imageType(file(image))
                            imageCount++
                        }
                        // Mixed entries retain external URIs. ClipboardService checks
                        // this app's grant authority for every URI before committing.
                    }
                    require(imageCount > 0 && includesPrimary) { "没有可发布的图片" }
                    // clearCallingIdentity is essential: the app UID owns this grantable provider.
                    requireNotNull(context).getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                    Bundle.EMPTY
                }
                "release" -> { val uri = Uri.parse(requireNotNull(arg)); val target = file(uri)
                    requireNotNull(context).revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    check(!target.exists() || target.delete()) { "无法回收剪贴板图片" }; Bundle.EMPTY }
                "collect" -> {
                    val keep = extras?.getStringArrayList("keep").orEmpty().map { file(Uri.parse(it)).name }.toSet()
                    directory.listFiles().orEmpty().filter { it.name !in keep }.forEach { old ->
                        val uri = Uri.Builder().scheme("content").authority(authority).appendPath(old.name).build()
                        requireNotNull(context).revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        check(old.delete()) { "无法回收旧剪贴板图片" }
                    }; Bundle.EMPTY
                }
                else -> error("未知图片操作")
            }
        } } finally { Binder.restoreCallingIdentity(identity) }
    }
    private fun imageType(file: File): String {
        if(!file.isFile) throw FileNotFoundException("剪贴板图片已释放")
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        require(options.outWidth in 1..16384 && options.outHeight in 1..16384 && options.outWidth.toLong() * options.outHeight <= 64L * 1024 * 1024) { "图片尺寸或格式不支持" }
        return requireNotNull(options.outMimeType).also { require(it.startsWith("image/")) }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = synchronized(lock) {
        require(mode == "r") { "剪贴板图片只允许读取" }; ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri: Uri): String = synchronized(lock) { imageType(file(uri)) }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor = synchronized(lock) {
        val target = file(uri); val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        MatrixCursor(columns).apply { addRow(columns.map { when(it) { OpenableColumns.DISPLAY_NAME -> "clipboard-image"; OpenableColumns.SIZE -> target.length(); else -> null } }) }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = error("只读图片")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("只读图片")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("只读图片")
}
