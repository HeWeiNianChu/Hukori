package com.hewei.hukori.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import java.io.File
import android.database.MatrixCursor
import android.provider.OpenableColumns
import com.hewei.hukori.runtime.ExternalAttachmentStore

/** Read-only execution artifacts. Neither exported path input nor URI grants permit private files. */
class ExternalShareProvider : ContentProvider() {
    override fun onCreate()=true
    private fun artifact(uri:Uri):File {
        val uid=Binder.getCallingUid()
        check(uid==Process.myUid() || uid==Process.SYSTEM_UID) { "仅本应用及系统执行器可以读取分享附件" }
        val ctx=requireNotNull(context)
        require(uri.scheme=="content" && uri.authority=="${ctx.packageName}.external-shares" && uri.query==null && uri.fragment==null)
        val parts=uri.pathSegments
        require(parts.size==2 && parts[1].matches(Regex("[0-9]{1,2}")))
        return ExternalAttachmentStore.resolve(File(ctx.filesDir,"external-shares"),parts[0],parts[1].toInt())
    }
    override fun openFile(uri:Uri,mode:String):ParcelFileDescriptor {
        require(mode=="r")
        return ParcelFileDescriptor.open(artifact(uri),ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri:Uri):String { artifact(uri);return "application/octet-stream" }
    override fun query(uri:Uri,projection:Array<out String>?,selection:String?,selectionArgs:Array<out String>?,sortOrder:String?):Cursor {
        val file=artifact(uri)
        val columns=projection ?: arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)
        return MatrixCursor(columns).apply { addRow(columns.map { when(it) { OpenableColumns.DISPLAY_NAME->file.name;OpenableColumns.SIZE->file.length();else->null } }) }
    }
    override fun insert(uri:Uri,values:ContentValues?):Uri?=error("只读附件")
    override fun delete(uri:Uri,selection:String?,selectionArgs:Array<out String>?)=error("只读附件")
    override fun update(uri:Uri,values:ContentValues?,selection:String?,selectionArgs:Array<out String>?)=error("只读附件")
}
