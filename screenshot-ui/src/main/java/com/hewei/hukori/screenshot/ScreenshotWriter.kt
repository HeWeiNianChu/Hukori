package com.hewei.hukori.screenshot

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.MediaStore
import com.hewei.hukori.model.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Owns only newly-created outputs. A committed file survives indexing/feedback/execution exit. */
internal class ScreenshotWriter(private val context: Context, private val authority: String) {
    companion object {
        fun usesMediaStore(spec: ScreenshotSpec) = spec.storage == ScreenshotStorage.GALLERY &&
            Build.VERSION.SDK_INT >= 29 && spec.mediaIndex && !File(spec.directory).isAbsolute &&
            spec.directory.substringBefore('/') in setOf("Pictures", "DCIM")
    }
    data class Output(val result: ScreenshotResult, val release: AutoCloseable?, val descriptor: ParcelFileDescriptor? = null,
        val indexFile: File? = null, val publishUri: Uri? = null) {
        fun open(): ParcelFileDescriptor {
            val owned=requireNotNull(descriptor) { "图片没有有效的执行期句柄" }
            // Reopen, not dup: each reader owns an independent file offset.
            return synchronized(owned) { ParcelFileDescriptor.open(File("/proc/self/fd/${owned.fd}"),ParcelFileDescriptor.MODE_READ_ONLY) }
        }
    }
    fun write(bitmap: Bitmap, request: ScreenshotRequest, rect: ScreenshotRect, capturedAt: Long, check: () -> Unit): Output {
        val spec=request.spec
        check()
        val expected=ScreenshotAction.outputSize(spec,rect)
        require(bitmap.width==expected.first && bitmap.height==expected.second) { "截图尺寸与请求缩放不一致" }
        val stem=spec.fileName.ifBlank { "Screenshot_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.ROOT).format(Date(capturedAt))}" }
            .removeSuffix(".png").removeSuffix(".jpeg").removeSuffix(".jpg")
        val name="${stem}_${UUID.randomUUID()}.${spec.format.extension}"
        val format=if(spec.format==ScreenshotFormat.PNG)Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        fun encode(file:File) {
            FileOutputStream(file).use { out ->
                check(bitmap.compress(format,spec.jpegQuality,out)) { "截图编码失败" };out.fd.sync()
            }
            check();check(file.length()>0) { "截图文件为空" }
        }
        fun result(uri:String,path:String?=null,temporary:Boolean=false)=ScreenshotResult(uri,path,bitmap.width,bitmap.height,
            spec.displayId.toInt(),capturedAt,rect,spec.format.mime,temporary)
        if(spec.storage==ScreenshotStorage.TEMPORARY) {
            val directory=File(context.cacheDir,"hukori-screenshots").apply { check(mkdirs() || isDirectory) }
            val target=File.createTempFile("hukori-", ".${spec.format.extension}",directory)
            try {
                encode(target)
                val descriptor=ParcelFileDescriptor.open(target,ParcelFileDescriptor.MODE_READ_ONLY)
                try {
                    check(target.delete()) { "临时截图无法解除目录项" }
                    return Output(result("content://$authority/${request.id}",temporary=true),
                        AutoCloseable { synchronized(descriptor) { descriptor.close() } },descriptor)
                } catch(t:Throwable) { descriptor.close();throw t }
            } finally { target.delete() }
        }
        // MediaStore accepts image RELATIVE_PATH only under Pictures/DCIM. Other locations are
        // actual filesystem writes and optional scanning; never silently redirect a requested path.
        val relative=spec.directory
        val indexedCollection=usesMediaStore(spec)
        if(indexedCollection) {
            val resolver=context.contentResolver
            val values=ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME,name);put(MediaStore.Images.Media.MIME_TYPE,spec.format.mime)
                put(MediaStore.Images.Media.RELATIVE_PATH,relative);put(MediaStore.Images.Media.IS_PENDING,1)
                put(MediaStore.Images.Media.DATE_TAKEN,capturedAt)
            }
            val uri=resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values) ?: error("无法在指定图库目录创建截图")
            var written=false
            var descriptor:ParcelFileDescriptor?=null
            try {
                val fd=resolver.openFileDescriptor(uri,"w") ?: error("无法打开图库截图")
                ParcelFileDescriptor.AutoCloseOutputStream(fd).use { out ->
                    check(bitmap.compress(format,spec.jpegQuality,out)) { "截图编码失败" };out.fd.sync()
                }
                descriptor=resolver.openFileDescriptor(uri,"r") ?: error("图库图片不可读")
                check(descriptor.statSize>0) { "图库图片为空" };check()
                written=true
                val readable=uri.buildUpon().encodedAuthority("${request.userId}@${uri.encodedAuthority}").build().toString()
                // Bytes are complete. Publishing/querying MediaStore belongs to the independent
                // index deadline, so a blocked media provider cannot revoke or recapture this image.
                val owned=requireNotNull(descriptor);descriptor=null
                return Output(result("content://$authority/${request.id}").copy(mediaIndex=ScreenshotMediaIndex.UNKNOWN,
                    mediaUri=readable,uriLifetime=ScreenshotUriLifetime.EXECUTION),
                    AutoCloseable { synchronized(owned) { owned.close() } },owned,publishUri=uri)
            } finally {
                descriptor?.close()
                if(!written)resolver.delete(uri,null,null)
            }
        }
        val directory=if(File(relative).isAbsolute)File(relative) else File(externalDirectory(request.userId),relative)
        try { check(directory.isDirectory || directory.mkdirs()) { "目录不存在且无法创建" } }
        catch(t:Throwable) { throw IllegalStateException("截图目录不可写：$relative / ${t.message}",t) }
        val canonical=directory.canonicalFile
        val temporary=try { File.createTempFile(".hukori-screenshot-", ".part",canonical) }
            catch(t:Throwable) { throw IllegalStateException("截图目录不可写：$relative / ${t.message}",t) }
        var descriptor:ParcelFileDescriptor?=null
        try {
            encode(temporary)
            val destination=File(canonical,name)
            descriptor=ParcelFileDescriptor.open(temporary,ParcelFileDescriptor.MODE_READ_ONLY)
            // Same-directory rename publishes only a fully encoded file; UUID + no REPLACE_EXISTING
            // preserves existing user images. No shared .nomedia is created or removed.
            Files.move(temporary.toPath(),destination.toPath())
            val owned=requireNotNull(descriptor);descriptor=null
            return Output(result("content://$authority/${request.id}",destination.absolutePath).copy(
                uriLifetime=ScreenshotUriLifetime.EXECUTION,mediaIndex=if(spec.mediaIndex)ScreenshotMediaIndex.UNKNOWN else ScreenshotMediaIndex.NOT_REQUESTED),
                AutoCloseable { synchronized(owned) { owned.close() } },owned,if(spec.mediaIndex)destination else null)
        } finally { descriptor?.close();temporary.delete() }
    }
    private fun externalDirectory(userId:Int):File {
        if(userId==Process.myUid()/100000)return Environment.getExternalStorageDirectory()
        val type=Class.forName("android.os.Environment\$UserEnvironment")
        val owner=type.getConstructor(Int::class.javaPrimitiveType).newInstance(userId)
        val values=type.getMethod("getExternalDirs").invoke(owner) as Array<*>
        return values.firstOrNull() as? File ?: error("指定用户没有公共存储目录")
    }
}
