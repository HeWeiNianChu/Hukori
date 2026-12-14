package com.hewei.hukori.data

import android.content.*
import android.database.Cursor
import android.net.Uri
import android.os.*
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.ipc.Protocol

class BridgeProvider : ContentProvider() {
    private val wallpaperImages by lazy { WallpaperImages(requireNotNull(context).applicationContext) }
    private val repo get() = (context!!.applicationContext as HukoriApplication).repository
    override fun onCreate() = true
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val uid = Binder.getCallingUid()
        when (method) {
            Protocol.WALLPAPER_IMAGES -> {
                check(uid == Process.SYSTEM_UID) { "Only system UID can prepare runtime wallpaper" }
                return Bundle().apply { putBinder(Protocol.BINDER, wallpaperImages) }
            }
            Protocol.NOTIFICATION_ICON -> {
                check(context!!.packageManager.getPackagesForUid(uid).orEmpty().contains("com.android.systemui"))
                val uri=requireNotNull(extras?.getString("uri"))
                require(uri.length<=4096 && Uri.parse(uri).scheme=="content")
                val identity=Binder.clearCallingIdentity()
                try { return AppNotificationBridge.image(requireNotNull(context),uri,extras.getBoolean("small")) }
                finally { Binder.restoreCallingIdentity(identity) }
            }
            Protocol.NATIVE_NOTIFICATION -> {
                check(uid==Process.SYSTEM_UID)
                return AppNotificationBridge.native(requireNotNull(context),requireNotNull(extras))
            }
            Protocol.POST_NOTIFICATION -> {
                check(uid == Process.SYSTEM_UID) { "Only system UID can post app notifications" }
                return AppNotificationBridge.post(requireNotNull(context),requireNotNull(extras))
            }
            Protocol.SHOW_TOAST -> {
                check(uid == Process.SYSTEM_UID) { "Only system UID can show app toast" }
                return AppToastBridge.show(requireNotNull(context),requireNotNull(extras))
            }
            Protocol.RETIRE -> {
                check(uid==Process.SYSTEM_UID)
                val binder=extras?.getBinder(Protocol.BINDER) ?: error("Missing retiring binder")
                check(repo.retireRuntime(binder)){"runtime_client_not_retired"}
                return Bundle().apply{putBoolean(Protocol.RETIRE_ACK,true)}
            }
            Protocol.REGISTER -> {
                check(uid == Process.SYSTEM_UID) { "Only system UID can register" }
                val binder = extras?.getBinder(Protocol.BINDER) ?: error("Missing binder")
                repo.releaseStartupWorkGate()
                repo.registerRuntime(binder,extras.getBinder(Protocol.STORE_BINDER))
                return Bundle()
            }
            Protocol.PERSIST -> {
                check(uid == Process.SYSTEM_UID)
                val payload = extras?.getString(Protocol.PAYLOAD) ?: error("Missing snapshot")
                repo.releaseStartupWorkGate()
                repo.acceptRuntimeSnapshot(payload)
                return Bundle()
            }
            Protocol.CONNECT -> {
                val packages = context!!.packageManager.getPackagesForUid(uid).orEmpty()
                check((uid == Process.myUid() || packages.contains("com.android.systemui")) ) { "No enabled rule for caller" }
                repo.releaseStartupWorkGate()
                return Bundle().apply { repo.runtime.value?.asBinder()?.let { putBinder(Protocol.BINDER, it) }; repo.client?.remote?.asBinder()?.let { putBinder(Protocol.STORE_BINDER,it) } }
            }
            Protocol.CONNECT_PEER -> {
                check(context!!.packageManager.getPackagesForUid(uid).orEmpty().isNotEmpty())
                repo.releaseStartupWorkGate()
                // Discovery grants no management or store permission. Every runtime method authenticates its caller.
                return Bundle().apply {repo.runtime.value?.asBinder()?.let{putBinder(Protocol.BINDER,it)}}
            }
            else -> error("Unknown method")
        }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = throw UnsupportedOperationException()
}
