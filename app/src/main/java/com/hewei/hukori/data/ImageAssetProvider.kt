package com.hewei.hukori.data

import android.content.*
import android.database.Cursor
import android.net.Uri
import android.os.*
import com.hewei.hukori.model.WallpaperAction

/** Private original assets are available only to this app and its authenticated system runtime. */
class ImageAssetProvider : ContentProvider() {
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val caller = Binder.getCallingUid()
        check(caller == Process.myUid() || caller == Process.SYSTEM_UID)
        require(mode == "r" && uri.pathSegments.size == 1)
        val lease = ImageAssetStore.get(requireNotNull(context)).acquire(requireNotNull(uri.lastPathSegment))
        return try { ParcelFileDescriptor.open(lease.file, ParcelFileDescriptor.MODE_READ_ONLY, Handler(Looper.getMainLooper())) { ImageAssetStore.get(requireNotNull(context)).releaseLater(lease) } }
        catch (t: Throwable) { lease.close(); throw t }
    }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        check(Binder.getCallingUid()==Process.SYSTEM_UID || Binder.getCallingUid()==Process.myUid())
        require(method=="owner" && arg!=null && arg.matches(Regex("notification:[a-f0-9]{64}:[a-zA-Z0-9-]{1,80}")))
        val ids=requireNotNull(extras?.getStringArrayList("images")).toSet()
        require(ids.size<=512)
        ImageAssetStore.get(requireNotNull(context)).owner(arg,ids)
        return Bundle.EMPTY
    }
    override fun getType(uri: Uri) = "application/octet-stream"
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = throw UnsupportedOperationException()
}
