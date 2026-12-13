package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import com.hewei.hukori.model.FileMediaTriggers as F

/** Bind the owner to the installed system component, not a peer's self-reported provider. */
internal object FileMediaNativeHosts {
    data class Host(val packageName:String,val process:String)
    fun select(context:Context,provider:String):Host {
        val pm=context.packageManager
        if(provider in F.media || provider==F.DOWNLOAD) {
            val authority=if(provider in F.media)"media" else "downloads"
            val info=requireNotNull(pm.resolveContentProvider(authority,0)) { "$authority 系统提供程序未找到" }
            check(enabled(pm,info.packageName,info.name,info.enabled) && system(pm,info.applicationInfo)) { "$authority 提供程序未启用或不是系统应用" }
            return Host(info.packageName,requireNotNull(info.processName))
        }
        check(provider==F.SCREEN_RECORD)
        val vendors=listOf("com.oplus.screenrecorder","com.miui.screenrecorder").mapNotNull { pkg ->
            val info=try{pm.getPackageInfo(pkg,PackageManager.GET_SERVICES)}catch(_:PackageManager.NameNotFoundException){return@mapNotNull null}
            if(info.applicationInfo?.let { system(pm,it) }!=true)return@mapNotNull null
            val services=info.services.orEmpty().filter { enabled(pm,it.packageName,it.name,it.enabled) && it.name in setOf("com.oplus.screenrecorder.RecorderService","com.miui.screenrecorder.service.RecorderService") }
            if(services.isEmpty())return@mapNotNull null
            val processes=services.map { it.processName }.distinct();check(processes.size==1){"系统录屏宿主不唯一"}
            Host(pkg,processes.single())
        }
        check(vendors.size<=1){"系统录屏应用不唯一"}
        vendors.singleOrNull()?.let { return it }
        val info=pm.getPackageInfo("com.android.systemui",PackageManager.GET_SERVICES)
        check(info.applicationInfo?.let { system(pm,it) }==true){"系统录屏应用不可用"}
        val service=info.services.orEmpty().singleOrNull { it.name=="com.android.systemui.screenrecord.RecordingService" && enabled(pm,it.packageName,it.name,it.enabled) }
            ?: error("系统录屏服务未找到")
        return Host(service.packageName,service.processName)
    }
    private fun enabled(pm:PackageManager,pkg:String,name:String,manifest:Boolean)=when(pm.getComponentEnabledSetting(ComponentName(pkg,name))) {
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> manifest
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        else -> false
    }
    private fun system(pm:PackageManager,info:ApplicationInfo):Boolean {
        val enabled=when(pm.getApplicationEnabledSetting(info.packageName)) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> info.enabled
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
            else -> false
        }
        return enabled && info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)!=0
    }
}
