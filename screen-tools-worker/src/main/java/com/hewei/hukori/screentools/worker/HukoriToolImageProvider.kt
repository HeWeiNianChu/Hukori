package com.hewei.hukori.screentools.worker

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns

/** Android enforces the per-URI grants; external callers never receive write/delete access. */
class HukoriToolImageProvider : ContentProvider() {
    override fun onCreate() = true
    private fun image(uri: Uri): java.io.File {
        require(uri.authority==requireNotNull(context).packageName+".screen-tools-images" && uri.pathSegments.size==2 && uri.pathSegments[0]=="images")
        return HukoriToolImageStore(requireNotNull(context)).file(uri.pathSegments[1]).also {require(it.isFile)}
    }
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode=="r") { "只允许读取图片" }
        return ParcelFileDescriptor.open(image(uri),ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri: Uri): String { image(uri);return "image/png" }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        val file=image(uri);val columns=projection?.filter {it in setOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)}?.toTypedArray() ?: arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {addRow(columns.map {if(it==OpenableColumns.SIZE)file.length() else file.name})}
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
}
