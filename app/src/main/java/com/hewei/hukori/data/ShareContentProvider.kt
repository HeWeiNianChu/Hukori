package com.hewei.hukori.data

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.*
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.*
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.*

/** Copies only explicitly supplied descriptors; no receiver can address arbitrary source paths. */
class ShareContentProvider : ContentProvider() {
    private val lock = Any()
    private val main = Handler(Looper.getMainLooper())
    // Keep failed owners for explicit recovery; their expired deadlines must not form a retry loop.
    private val failedExpirations = HashSet<String>()
    @Volatile private var closed = false
    private val directory by lazy { File(requireNotNull(context).cacheDir, "hukori-outgoing-shares").apply {
        check(isDirectory || mkdirs()) { "无法创建分享暂存目录" }
    } }
    private val cleanup = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(1), { r -> Thread(r,"HukoriShareExpiry") })
    private val authority get() = "${requireNotNull(context).packageName}.share-content"
    private val expiry = Runnable {
        if (!closed) {
            val existing = runCatching { File(requireNotNull(context).cacheDir, "hukori-outgoing-shares") }.getOrNull()
            if (existing != null && (!existing.isDirectory || existing.list().isNullOrEmpty())) return@Runnable
            try { cleanup.execute {
                synchronized(lock) {
                    if (!closed) {
                        runCatching { collect(retryFailed = false) }
                            .onFailure { android.util.Log.e("HukoriShare", "附件到期回收失败", it) }
                        // An independent attachment still owns its deadline after another cleanup fails.
                        runCatching { schedule() }
                            .onFailure { android.util.Log.e("HukoriShare", "附件回收截止安排失败", it) }
                    }
                }
            } } catch (failure: RejectedExecutionException) { if (!closed) throw failure }
        }
    }
    private fun uri(id: String) = Uri.Builder().scheme("content").authority(authority).appendPath(id).build()
    private fun id(value: Uri): String {
        require(value.scheme == "content" && value.authority == authority && value.query == null && value.fragment == null)
        return value.pathSegments.single().also { require(it.matches(Regex("[0-9a-f-]{36}"))) }
    }
    private fun metadata(id: String): JSONObject = JSONObject(File(directory, "$id.json").readText())
    private fun artifact(value: Uri): Pair<File, JSONObject> {
        val id = id(value)
        val data = runCatching { metadata(id) }.getOrElse { throw FileNotFoundException("分享附件已失效") }
        if (!data.optBoolean("ready") || data.getLong("expires") <= System.currentTimeMillis()) throw FileNotFoundException("分享附件已过期")
        return File(directory, id).also { if (!it.isFile) throw FileNotFoundException("分享附件已失效") } to data
    }
    private fun release(id: String) {
        var failure: Throwable? = null
        fun attempt(block: () -> Unit) { try { block() } catch (error: Throwable) {
            if (failure == null) failure = error else failure!!.addSuppressed(error)
        } }
        attempt { requireNotNull(context).revokeUriPermission(uri(id), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val file = File(directory, id)
        attempt { check(!file.exists() || file.delete()) { "分享附件回收失败" } }
        // Retain the metadata/owner after any failed cleanup, so a later explicit collection
        // can retry revocation; losing the record is not evidence that a grant was released.
        if (failure == null) attempt {
            val info = File(directory, "$id.json")
            check(!info.exists() || info.delete()) { "分享元数据回收失败" }
        }
        if (failure == null) failedExpirations.remove(id) else {
            // Only retained metadata owns a retry; arbitrary missing UUIDs must not grow this set.
            if (File(directory, "$id.json").isFile) failedExpirations.add(id)
            throw failure!!
        }
    }
    private fun collect(retryFailed: Boolean = true) {
        val now = System.currentTimeMillis()
        var failure: Throwable? = null
        fun attempt(block: () -> Unit) { try { block() } catch (error: Throwable) {
            if (failure == null) failure = error else failure!!.addSuppressed(error)
        } }
        directory.listFiles().orEmpty().filter { it.extension == "json" }.forEach { file ->
            val key = file.name.removeSuffix(".json")
            if ((retryFailed || key !in failedExpirations) &&
                runCatching { metadata(key).getLong("expires") <= now }.getOrDefault(true)) attempt { release(key) }
        }
        // A process exit during import leaves no metadata and cannot publish a readable URI.
        directory.listFiles().orEmpty().filter { it.extension != "json" && !File(directory, "${it.name}.json").exists() }
            .forEach { attempt { check(it.delete()) { "分享临时文件回收失败" } } }
        failure?.let { throw it }
    }
    private fun schedule() {
        main.removeCallbacks(expiry)
        if (closed) return
        val next = directory.listFiles().orEmpty().filter {
            it.extension == "json" && it.name.removeSuffix(".json") !in failedExpirations
        }.mapNotNull { runCatching { JSONObject(it.readText()).getLong("expires") }.getOrNull() }.minOrNull() ?: return
        main.postDelayed(expiry, (next - System.currentTimeMillis()).coerceAtLeast(1))
    }
    override fun onCreate(): Boolean { main.post(expiry); return true }
    override fun shutdown() {
        synchronized(lock) { closed = true; main.removeCallbacks(expiry) }
        cleanup.shutdown(); super.shutdown()
    }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val caller = Binder.getCallingUid()
        check(caller == Process.SYSTEM_UID || caller == Process.myUid()) { "分享控制调用方无效" }
        val identity = Binder.clearCallingIdentity()
        try { return synchronized(lock) {
            check(!closed) { "分享服务已退出" }
            when (method) {
                "reserve" -> {
                    collect()
                    val records = directory.listFiles().orEmpty().filter { it.extension == "json" }
                    require(records.size < 128) { "暂存分享附件数量已满" }
                    // Reserve a full per-file allowance before exposing a writer, so simultaneous
                    // imports cannot evade the aggregate bound. Only our authenticated owner writes.
                    val occupied = records.sumOf { record ->
                        val data = JSONObject(record.readText())
                        if (data.optBoolean("ready")) File(directory,record.name.removeSuffix(".json")).length() else MAX_FILE_BYTES
                    }
                    require(occupied <= MAX_TOTAL_BYTES - MAX_FILE_BYTES) { "分享暂存空间不足" }
                    val key = UUID.randomUUID().toString()
                    try {
                        val request = requireNotNull(extras)
                        val info = JSONObject().put("name", request.getString("name", "attachment").take(255))
                            .put("mime", request.getString("mime", "application/octet-stream").take(255))
                            .put("ready", false).put("expires", System.currentTimeMillis() + 24L * 60 * 60 * 1000)
                        File(directory, "$key.json").writeText(info.toString())
                        check(File(directory, key).createNewFile()) { "分享暂存文件创建失败" }
                        schedule()
                        // openFile's Binder return closes the provider's descriptor copy. A PFD
                        // nested in a call() Bundle does not receive WRITE_RETURN_VALUE.
                        Bundle().apply { putString("uri", uri(key).toString()) }
                    } catch (failure: Throwable) { runCatching { release(key) }.exceptionOrNull()?.let(failure::addSuppressed); throw failure }
                }
                "commit" -> {
                    val key = id(Uri.parse(requireNotNull(arg)))
                    val info = metadata(key)
                    check(!info.optBoolean("ready") && info.optBoolean("writerOpened") && info.getLong("expires") > System.currentTimeMillis()) { "分享导入已结束" }
                    val file = File(directory,key)
                    require(file.isFile && file.length() <= MAX_FILE_BYTES) { "分享附件超出单文件 64 MiB 上限" }
                    val temporary = File(directory,"$key.new")
                    try {
                        temporary.writeText(info.put("ready",true).toString())
                        check(temporary.renameTo(File(directory,"$key.json"))) { "分享导入确认失败" }
                    } finally { if (temporary.exists()) check(temporary.delete()) { "分享元数据临时文件清理失败" } }
                    Bundle.EMPTY
                }
                "prepare" -> {
                    val request = requireNotNull(extras)
                    val files = request.getStringArrayList("uris").orEmpty().map { Uri.parse(it).also(::artifact) }
                    require(files.size <= 16)
                    val text = request.getString("text").orEmpty(); require(text.length <= 262144)
                    val mime = request.getString("mime").orEmpty().ifEmpty {
                        val types = files.map { artifact(it).second.getString("mime") }.distinct()
                        when { types.isEmpty() -> "text/plain"; types.size == 1 -> types.single(); else -> "*/*" }
                    }
                    val send = Intent(if (files.size > 1) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).setType(mime)
                    if (text.isNotEmpty()) send.putExtra(Intent.EXTRA_TEXT, text)
                    if (files.size == 1) send.putExtra(Intent.EXTRA_STREAM, files.single())
                    if (files.size > 1) send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files))
                    if (files.isNotEmpty()) {
                        send.clipData = ClipData("附件", arrayOf(mime), ClipData.Item(files.first())).apply { files.drop(1).forEach { addItem(ClipData.Item(it)) } }
                        send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val chooser = Intent.createChooser(send, request.getString("title").orEmpty().ifEmpty { null }).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    // The system sender supplies its own launch privilege. The creator only
                    // contributes its visible-window eligibility on newer Android releases.
                    val options = if (Build.VERSION.SDK_INT >= 35) ActivityOptions.makeBasic().apply {
                        setPendingIntentCreatorBackgroundActivityStartMode(
                            if (Build.VERSION.SDK_INT >= 36) ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE
                            else ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
                        )
                    }.toBundle() else null
                    val pending = PendingIntent.getActivity(requireNotNull(context), UUID.randomUUID().hashCode(), chooser,
                        PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE, options)
                    Bundle().apply { putParcelable("intent", pending) }
                }
                "release" -> { release(id(Uri.parse(requireNotNull(arg)))); schedule(); Bundle.EMPTY }
                else -> error("未知分享操作")
            }
        } } finally { Binder.restoreCallingIdentity(identity) }
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = synchronized(lock) {
        check(!closed) { "分享服务已退出" }
        if (mode == "w") {
            val caller = Binder.getCallingUid()
            check(caller == Process.SYSTEM_UID || caller == Process.myUid()) { "分享附件不允许写入" }
            val key = id(uri)
            val info = metadata(key)
            check(!info.optBoolean("ready") && !info.optBoolean("writerOpened") && info.getLong("expires") > System.currentTimeMillis()) { "分享写入已结束" }
            File(directory, "$key.json").writeText(info.put("writerOpened", true).toString())
            ParcelFileDescriptor.open(File(directory, key), ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_TRUNCATE)
        } else {
            require(mode == "r"); ParcelFileDescriptor.open(artifact(uri).first, ParcelFileDescriptor.MODE_READ_ONLY)
        }
    }
    override fun getType(uri: Uri): String = synchronized(lock) { artifact(uri).second.getString("mime") }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor = synchronized(lock) {
        val (file, info) = artifact(uri); val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        MatrixCursor(columns).apply { addRow(columns.map { when (it) { OpenableColumns.DISPLAY_NAME -> info.getString("name"); OpenableColumns.SIZE -> file.length(); else -> null } }) }
    }
    companion object {
        const val MAX_FILE_BYTES = 64L * 1024 * 1024
        const val MAX_TOTAL_BYTES = 256L * 1024 * 1024
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = error("只读分享附件")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("只读分享附件")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("只读分享附件")
}
