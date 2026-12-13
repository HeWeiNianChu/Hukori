package com.hewei.hukori.discovery

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Process
import com.hewei.hukori.model.*

class DiscoveryService : Service() {
    private val resolverHolder = lazy { DexKitResolver(java.io.File(cacheDir, "dexkit").absolutePath) }
    private val resolver by resolverHolder
    override fun onDestroy() {
        if (resolverHolder.isInitialized()) resolver.close()
        super.onDestroy()
    }
    override fun onBind(intent: Intent) = object : IDiscovery.Stub() {
        override fun resolve(specification: String): String {
            check(Binder.getCallingUid() == Process.myUid())
            require(specification.length <= 8192)
            val spec = Wire.json.decodeFromString<HookSpec>(specification)
            val app = packageManager.getApplicationInfo(spec.packageName, 0)
            val paths = (listOf(app.sourceDir) + app.splitSourceDirs.orEmpty()).toTypedArray()
            val info = packageManager.getPackageInfo(spec.packageName, 0)
            val version = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            return resolver.resolve(specification, paths, version)
        }
    }
}
