package com.hewei.hukori.hook

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import com.hewei.hukori.runtime.ApplicationSwitchSessions
import com.hewei.hukori.runtime.SystemStateRuntime
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class ForegroundStopProtectionTest {
    private val context: Application get() = RuntimeEnvironment.getApplication()
    private fun controls() = ApplicationControls(context, SystemControlAccess(javaClass.classLoader!!), 0,
        ApplicationSwitchSessions({ 0L }), { _, _, _, _ ->
            error("Foreground identity protection must not resolve application-set membership")
        })
    private fun install(pkg: String, uid: Int, home: Boolean = false) {
        val app = ApplicationInfo().apply { packageName = pkg; this.uid = uid; enabled = true }
        shadowOf(context.packageManager).installPackage(PackageInfo().apply { packageName = pkg; applicationInfo = app })
        if(home) shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), ResolveInfo().apply {
                activityInfo = ActivityInfo().apply { packageName = pkg; name = "$pkg.Home"; applicationInfo = app }
            })
    }
    private fun foreground(pkg: String, uid: Int = 10123) =
        ApplicationTaskAccess.Foreground(17, uid / 100000, ComponentName(pkg, "$pkg.Activity"), uid)
    private fun assertBlocked(control: ApplicationControls, target: ApplicationTaskAccess.Foreground) {
        var writes = 0
        assertThrows(IllegalArgumentException::class.java) {
            SystemStateRuntime.stopForeground<ApplicationTaskAccess.Foreground>({ target }, control::verifyForeground, {}) { writes++ }
        }
        assertEquals(0, writes)
    }
    @Test fun validTargetPassesButChangedUidOrAnotherUserCannotBeStopped() {
        val pkg = "com.hewei.hukori.fixture"; install(pkg, 10123)
        shadowOf(context.packageManager).setPackagesForUid(10123, pkg)
        val control = controls()
        control.verifyForeground(foreground(pkg))
        assertBlocked(control, foreground(pkg, 10124))
        assertBlocked(control, foreground(pkg, 1_010_123))
    }
    @Test fun launcherAndItsSharedUidPackageAreProtectedByTheProductionGuard() {
        val pkg = "com.hewei.hukori.fixture"; val home = "com.hewei.hukori.homefixture"
        install(pkg, 10123); install(home, 10123, home = true)
        shadowOf(context.packageManager).setPackagesForUid(10123, pkg, home)
        val control = controls()
        assertBlocked(control, foreground(pkg)); assertBlocked(control, foreground(home))
    }
    @Test fun hukoriSharedUidAndIncompletePackageOwnershipAreProtected() {
        val pkg = "com.hewei.hukori.fixture"; install(pkg, 10123); install("com.hewei.hukori", 10123)
        shadowOf(context.packageManager).setPackagesForUid(10123, pkg, "com.hewei.hukori")
        val control = controls(); assertBlocked(control, foreground(pkg))
        shadowOf(context.packageManager).setPackagesForUid(10123)
        assertBlocked(control, foreground(pkg))
    }
}
