@file:Suppress("DEPRECATION")
package com.hewei.hukori.hook

import android.content.Context
import android.os.Build
import com.hewei.hukori.discovery.SystemDexResolver
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.io.File

/** Prepared once per installed provider identity on the SMS query lane. APK hashes and all
 * base/split DEX origins are validated by the shared resolver, with no database probe. */
internal class HukoriSmsProvider(private val context: Context) {
    private data class Identity(val pkg: String, val provider: String, val uid: Int, val version: Long,
        val updated: Long, val paths: List<String>)
    private val resolver = SystemDexResolver(File("/data/system/hukori/device/sms-provider-dex-cache"))
    private var cached: Pair<Identity, HukoriSmsProviderContracts.Prepared>? = null
    private fun identity(): Identity {
        val provider = context.packageManager.resolveContentProvider("sms", 0)
            ?: throw CapabilityUnavailable("短信 Provider 未就绪")
        require(provider.enabled && provider.applicationInfo.enabled && "sms" in provider.authority.orEmpty().split(';')) {
            "短信 Provider 身份不匹配"
        }
        val app = provider.applicationInfo
        val pkg = context.packageManager.getPackageInfo(provider.packageName, 0)
        val paths = (listOf(app.sourceDir) + app.splitSourceDirs.orEmpty()).map { File(it).canonicalPath }
        require(paths.isNotEmpty() && paths.size <= 32 && paths.distinct().size == paths.size)
        return Identity(provider.packageName, provider.name, app.uid,
            if(Build.VERSION.SDK_INT >= 28) pkg.longVersionCode else pkg.versionCode.toLong(), pkg.lastUpdateTime, paths)
    }
    fun prepare(): HukoriSmsProviderContracts.Prepared {
        val selected = identity()
        cached?.takeIf { it.first == selected }?.let { return it.second }
        val result = HukoriSmsProviderContracts.inspectPrepared(resolver, selected.paths.map(::File), selected.toString(), selected.provider)
        check(identity() == selected) { "短信 Provider 在准备期间发生变化" }
        cached = selected to result
        return result
    }
}
