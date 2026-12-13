package com.hewei.hukori.hook

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import com.hewei.hukori.model.ShareContent
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.runtime.RunToken
import java.io.File
import java.util.Locale

internal class ShareContentControl(
    private val context: Context,
    private val cleanup: (() -> Unit) -> Unit,
    private val endpoint: Uri = Uri.parse("content://com.hewei.hukori.share-content"),
) : InteractionAction() {
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        val resolver = context.contentResolver
        val imported = ArrayList<String>()
        var pending: PendingIntent? = null
        var mayHaveSubmitted = false
        var primaryFailure: Throwable? = null
        try {
            ShareContent.attachments(plan.text("attachments")).forEach { raw ->
                token.check()
                val uri = if (raw.startsWith('/')) Uri.fromFile(File(raw)) else Uri.parse(raw)
                val file = if (uri.scheme == "file") File(requireNotNull(uri.path)).canonicalFile else null
                if (file != null) require(file.isFile && file.canRead()) { "分享附件不可读取：${file.name}" }
                val cancellation = CancellationSignal()
                ShareImportCancellation(token, cleanup, cancellation::cancel).use { cancellationOwner ->
                    val name = file?.name ?: resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null, cancellation)?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0)?.take(255) else null
                    } ?: "attachment"
                    val mime = if (file == null) resolver.getType(uri) else MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT))
                    val fd = if (file == null) requireNotNull(resolver.openFileDescriptor(uri, "r", cancellation)) else ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
                    ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                        cancellationOwner.reader.set(input)
                        token.check()
                        val reply = requireNotNull(resolver.call(endpoint, "reserve", null, Bundle().apply {
                            putString("name", name); putString("mime", mime ?: "application/octet-stream")
                        })) { "分享附件暂存准备失败" }
                        val destination = requireNotNull(reply.getString("uri"))
                        imported += destination
                        val outputFd = requireNotNull(resolver.openFileDescriptor(Uri.parse(destination), "w", cancellation)) { "分享暂存写入失败" }
                        ParcelFileDescriptor.AutoCloseOutputStream(outputFd).use { output ->
                            cancellationOwner.writer.set(output)
                            try {
                                val buffer = ByteArray(32768); var size = 0L
                                while (true) {
                                    token.check()
                                    val count = input.read(buffer); if (count < 0) break
                                    check(count > 0) { "附件读取未取得数据" }
                                    size += count
                                    require(size <= 64L * 1024 * 1024) { "分享附件超出单文件 64 MiB 上限" }
                                    output.write(buffer, 0, count)
                                }
                            } finally { cancellationOwner.writer.compareAndSet(output, null) }
                        }
                        token.check(); resolver.call(endpoint, "commit", destination, null)
                    }
                    cancellationOwner.reader.set(null)
                }
            }
            token.check()
            val reply = resolver.call(endpoint, "prepare", null, Bundle().apply {
                putStringArrayList("uris", imported); putString("text", plan.text("text")); putString("mime", plan.text("mimeType")); putString("title", plan.text("title"))
            })
            @Suppress("DEPRECATION")
            val intent = requireNotNull(reply?.getParcelable<PendingIntent>("intent")) { "分享面板准备失败" }
            pending = intent
            token.check()
            // The system sender explicitly allows this user-requested activity launch. The app
            // creator still owns the attachment grants. A transport error is an unknown outcome.
            val options = ActivityOptions.makeBasic()
            if (Build.VERSION.SDK_INT >= 34) options.setPendingIntentBackgroundActivityStartMode(
                // Android 16's legacy ALLOWED mode excludes the system sender's
                // privileged/persistent-process exemption, even for this explicit action.
                if (Build.VERSION.SDK_INT >= 36) ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
                else ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED,
            )
            mayHaveSubmitted = true
            intent.send(context, 0, null, null, null, null, options.toBundle())
            return mapOf("status" to "SUBMITTED", "attachmentCount" to imported.size)
        } catch (failure: Throwable) { primaryFailure = failure; throw failure }
        finally {
            if (!mayHaveSubmitted) {
                var cleanup: Throwable? = null
                fun attempt(block: () -> Unit) { try { block() } catch (failure: Throwable) {
                    if (cleanup == null) cleanup = failure else cleanup!!.addSuppressed(failure)
                } }
                attempt { pending?.cancel() }
                imported.forEach { value -> attempt { resolver.call(endpoint, "release", value, null) } }
                cleanup?.let { failure -> if (primaryFailure != null) primaryFailure!!.addSuppressed(failure) else throw failure }
            }
        }
    }
}
