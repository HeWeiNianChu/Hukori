package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.ComponentInfo
import android.content.pm.PackageManager
import com.hewei.hukori.model.ScreenshotNativeEvents as S

internal object ScreenshotNativeHosts {
    data class Host(val process: String, val requested: Boolean, val saved: Boolean)

    fun select(context: Context, needs: ScreenshotRequirements): List<Host> {
        if (!needs.enabled) return emptyList()
        val pm = context.packageManager
        val vendors: List<List<Host>> = S.vendors.mapNotNull { pkg ->
            val info = try { pm.getPackageInfo(pkg, PackageManager.GET_SERVICES) }
                catch (_: PackageManager.NameNotFoundException) { return@mapNotNull null }
            if (info.applicationInfo?.let { systemApplication(pm, it) } != true) return@mapNotNull null
            val service = if (pkg == S.OPLUS) "$pkg.service.ScreenshotService" else "$pkg.TakeScreenshotService"
            if (info.services.orEmpty().none { it.name == service && enabled(pm, it) && it.processName == pkg }) return@mapNotNull null
            val remote = pkg == S.OPLUS && info.services.orEmpty().any {
                it.name == "androidx.work.multiprocess.RemoteWorkerService" && enabled(pm, it) && it.processName == "$pkg:activity"
            }
            buildList {
                add(Host(pkg, needs.requested, needs.saved))
                if (remote && needs.saved) add(Host("$pkg:activity", false, true))
            }
        }
        check(vendors.size <= 1) { "截图来源应用不唯一" }
        vendors.singleOrNull()?.let { return it }

        // The classes exist in every SystemUI process, but only the component's declared
        // process receives actual screenshots. Never infer the host from class availability.
        val info = pm.getPackageInfo(S.SYSTEM_UI, PackageManager.GET_SERVICES or PackageManager.GET_ACTIVITIES or PackageManager.MATCH_DISABLED_COMPONENTS)
        val app = requireNotNull(info.applicationInfo) { "截图来源应用信息缺失" }
        check(systemApplication(pm, app)) { "SystemUI 截图来源应用未启用或不是系统应用" }
        val services = info.services.orEmpty().filter { it.name == "${S.SYSTEM_UI}.screenshot.TakeScreenshotService" }
        check(services.size == 1) { "系统截图服务缺失或不唯一" }
        val service = services.single()
        check(enabled(pm, service)) { "系统截图服务未启用" }
        fun process(component: ComponentInfo): String {
            check(component.packageName == S.SYSTEM_UI) { "截图组件包身份不匹配" }
            val process = component.processName?.takeIf(String::isNotBlank)
                ?: app.processName?.takeIf(String::isNotBlank) ?: S.SYSTEM_UI
            check(S.accepts(process, setOf(S.SYSTEM_UI), process)) { "截图组件进程身份不匹配：$process" }
            return process
        }
        val result = linkedMapOf<String, Host>()
        val captureProcess = process(service)
        result[captureProcess] = Host(captureProcess, needs.requested, needs.saved)
        if (needs.saved) {
            val longActivities = info.activities.orEmpty().filter {
                it.name in setOf("${S.SYSTEM_UI}.screenshot.LongScreenshotActivity", "${S.SYSTEM_UI}.screenshot.scroll.LongScreenshotActivity") && enabled(pm, it)
            }
            check(longActivities.size <= 1) { "长截图保存组件不唯一" }
            longActivities.singleOrNull()?.let {
                val host = process(it)
                result.putIfAbsent(host, Host(host, false, true))
            }
        }
        return result.values.toList()
    }

    private fun systemApplication(pm: PackageManager, app: ApplicationInfo): Boolean =
        app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0 &&
            enabled(pm.getApplicationEnabledSetting(app.packageName), app.enabled)

    private fun enabled(pm: PackageManager, component: ComponentInfo): Boolean =
        enabled(pm.getComponentEnabledSetting(ComponentName(component.packageName, component.name)), component.enabled)

    private fun enabled(setting: Int, manifest: Boolean): Boolean = when (setting) {
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> manifest
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        else -> false
    }
}
