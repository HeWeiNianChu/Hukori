package com.hewei.hukori.hook

import android.app.Application
import android.content.pm.ApplicationInfo

class InjectedHookHelper(private val packageName:String,private val processName:String) {
    fun getCurrentApplication():Application?=runCatching{Class.forName("android.app.ActivityThread").getDeclaredMethod("currentApplication").invoke(null) as? Application}.getOrNull()
    fun getCurrentApplicationInfo():ApplicationInfo?=getCurrentApplication()?.applicationInfo
    fun getCurrentPackageName():String=packageName
    fun getCurrentProcessName():String=processName
}
