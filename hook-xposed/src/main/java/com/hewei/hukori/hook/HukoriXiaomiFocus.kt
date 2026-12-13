@file:Suppress("DEPRECATION")
package com.hewei.hukori.hook

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.hewei.hukori.discovery.SystemDexResolver
import java.io.File

/** Called only on the notification lane. Prepared value contains no plugin/native objects. */
internal class HukoriXiaomiFocus(private val inspect: ((List<File>, String) -> Boolean)? = null) {
    internal data class Identity(val uid: Int, val version: Long, val updated: Long, val paths: List<String>)
    private val resolver = SystemDexResolver(File("/data/system/hukori/device/notification-focus-dex-cache"))
    private data class Attempt(val identity: Identity, val supported: Boolean, val failed: Boolean)
    private var cached: Attempt? = null
    private fun identity(context: Context): Identity? {
        val pkg = try { context.packageManager.getPackageInfo("miui.systemui.plugin", 0) }
            catch(_: PackageManager.NameNotFoundException) { return null }
        val app = requireNotNull(pkg.applicationInfo)
        if(!app.enabled || app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0) return null
        val paths = (listOf(app.sourceDir) + app.splitSourceDirs.orEmpty()).map { File(it).canonicalPath }
        require(paths.isNotEmpty() && paths.size <= 32 && paths.distinct().size == paths.size)
        return Identity(app.uid, if(Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else pkg.versionCode.toLong(), pkg.lastUpdateTime, paths)
    }
    fun supported(context: Context, retryFailure: Boolean, check: () -> Unit): Boolean {
        val selected = identity(context) ?: run { cached = null; return false }
        return prepare(selected, retryFailure, check) { identity(context) == selected }
    }
    internal fun prepare(selected: Identity, retryFailure: Boolean, check: () -> Unit, isCurrent: () -> Boolean): Boolean {
        check()
        cached?.takeIf { it.identity == selected && (!it.failed || !retryFailure) }?.let { return it.supported }
        val result = runCatching {
            inspect?.invoke(selected.paths.map(::File), selected.toString())
                ?: HukoriXiaomiFocusContracts.inspect(resolver, selected.paths.map(::File), selected.toString())
        }
        check()
        check(isCurrent()) { "焦点通知插件在准备期间变化" }
        // Retain only the outcome, never a Throwable/native/plugin object. Automatic
        // updates reuse failed preparation; a new explicit POST, new installed identity
        // or owner lifecycle permits a controlled retry, without a background timer.
        cached = Attempt(selected, result.getOrDefault(false), result.isFailure)
        return result.getOrThrow()
    }
    fun clear() { cached = null }
}
