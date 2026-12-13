package com.hewei.hukori.data

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.model.ScreenshotAction

/** Non-exported, read-only broker. Image bytes stay in a PFD; the privileged owner keeps the file. */
class ScreenshotArtifactProvider : ContentProvider() {
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode=="r") { "截图只允许读取" }
        require(uri.pathSegments.size==1 && uri.lastPathSegment!!.matches(Regex("[a-zA-Z0-9-]{1,100}")))
        val repo=(requireNotNull(context).applicationContext as HukoriApplication).repository
        val runtime=repo.runtime.value ?: error("截图运行时未连接")
        check(runtime.protocolVersion>=ScreenshotAction.MIN_RUNTIME_VERSION)
        return runtime.openScreenshotArtifact(uri.lastPathSegment!!)
    }
    override fun getType(uri: Uri) = "image/*"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = error("只读截图")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = error("只读截图")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = error("只读截图")
}
