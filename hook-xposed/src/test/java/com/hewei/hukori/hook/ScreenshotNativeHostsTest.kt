package com.hewei.hukori.hook

import android.app.Application
import android.content.ComponentName
import android.content.pm.*
import com.hewei.hukori.model.ScreenshotNativeEvents as S
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[28,35],manifest=Config.NONE)
class ScreenshotNativeHostsTest {
    private val context:Application get()=RuntimeEnvironment.getApplication()
    private val both=ScreenshotRequirements(true,true)
    private fun install(pkg:String=S.SYSTEM_UI, process:String=pkg, longProcess:String?=process,
                        serviceEnabled:Boolean=true, system:Boolean=true, duplicate:Boolean=false):PackageInfo {
        val app=ApplicationInfo().apply { packageName=pkg;processName=pkg;enabled=true;flags=if(system)ApplicationInfo.FLAG_SYSTEM else 0;uid=10002 }
        val name=when(pkg) { S.SYSTEM_UI -> "$pkg.screenshot.TakeScreenshotService";S.OPLUS -> "$pkg.service.ScreenshotService";else -> "$pkg.TakeScreenshotService" }
        fun service()=ServiceInfo().apply { packageName=pkg;this.name=name;processName=process;enabled=serviceEnabled;applicationInfo=app }
        val info=PackageInfo().apply {
            packageName=pkg;applicationInfo=app
            services=if(duplicate)arrayOf(service(),service())else arrayOf(service())
            activities=longProcess?.let { host -> arrayOf(ActivityInfo().apply {
                packageName=pkg;this.name="$pkg.screenshot.scroll.LongScreenshotActivity";processName=host;enabled=true;applicationInfo=app
            }) }
        }
        shadowOf(context.packageManager).installPackage(info)
        return info
    }
    @Test fun manifestProcessSelectsTheRealHostWithoutSdkBranches() {
        for(host in listOf(S.SYSTEM_UI,S.SYSTEM_UI_SCREENSHOT,"${S.SYSTEM_UI}:capture_worker")) {
            install(process=host)
            assertEquals(listOf(ScreenshotNativeHosts.Host(host,true,true)),ScreenshotNativeHosts.select(context,both))
        }
    }
    @Test fun longExportHostIsSavedOnlyAndSharedProcessesAreDeduplicated() {
        install(process=S.SYSTEM_UI_SCREENSHOT,longProcess="${S.SYSTEM_UI}:long_capture")
        assertEquals(listOf(ScreenshotNativeHosts.Host(S.SYSTEM_UI_SCREENSHOT,true,true),
            ScreenshotNativeHosts.Host("${S.SYSTEM_UI}:long_capture",false,true)),ScreenshotNativeHosts.select(context,both))
        assertEquals(listOf(ScreenshotNativeHosts.Host(S.SYSTEM_UI_SCREENSHOT,true,false)),
            ScreenshotNativeHosts.select(context,ScreenshotRequirements(true,false)))
    }
    @Test fun missingDisabledForeignOrAmbiguousComponentsDoNotFallBackToMain() {
        assertThrows(PackageManager.NameNotFoundException::class.java) { ScreenshotNativeHosts.select(context,both) }
        install(serviceEnabled=false)
        assertThrows(IllegalStateException::class.java) { ScreenshotNativeHosts.select(context,both) }
        install(process="foreign.process")
        assertThrows(IllegalStateException::class.java) { ScreenshotNativeHosts.select(context,both) }
        install(duplicate=true)
        assertThrows(IllegalStateException::class.java) { ScreenshotNativeHosts.select(context,both) }
        install(system=false)
        assertThrows(IllegalStateException::class.java) { ScreenshotNativeHosts.select(context,both) }
    }
    @Test fun runtimeEnableOverridesAndDisabledApplicationsAreRespected() {
        val info=install(serviceEnabled=false)
        val pm=context.packageManager
        pm.setComponentEnabledSetting(ComponentName(S.SYSTEM_UI,info.services!!.single().name),PackageManager.COMPONENT_ENABLED_STATE_ENABLED,0)
        assertEquals(1,ScreenshotNativeHosts.select(context,both).size)
        pm.setComponentEnabledSetting(ComponentName(S.SYSTEM_UI,info.services!!.single().name),PackageManager.COMPONENT_ENABLED_STATE_DISABLED,0)
        assertThrows(IllegalStateException::class.java) { ScreenshotNativeHosts.select(context,both) }
        pm.setComponentEnabledSetting(ComponentName(S.SYSTEM_UI,info.services!!.single().name),PackageManager.COMPONENT_ENABLED_STATE_ENABLED,0)
        pm.setApplicationEnabledSetting(S.SYSTEM_UI,PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,0)
        assertThrows(IllegalStateException::class.java) { ScreenshotNativeHosts.select(context,both) }
    }
    @Test fun vendorSelectionAndAmbiguityRemainExplicit() {
        install(process=S.SYSTEM_UI_SCREENSHOT)
        install(pkg=S.MIUI,longProcess=null)
        assertEquals(listOf(ScreenshotNativeHosts.Host(S.MIUI,true,true)),ScreenshotNativeHosts.select(context,both))
        install(pkg=S.OPLUS,longProcess=null)
        assertThrows(IllegalStateException::class.java) { ScreenshotNativeHosts.select(context,both) }
    }
    @Test fun noSubscriptionNeedsNoPackageLookup() {
        assertTrue(ScreenshotNativeHosts.select(context,ScreenshotRequirements()).isEmpty())
    }
}
