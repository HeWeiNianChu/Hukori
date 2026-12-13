package com.hewei.hukori.runtime

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import com.hewei.hukori.model.InstalledApplication
import java.io.File

/** Context is already scoped to the intended Android user. Registration and worker belong to this owner. */
class AndroidApplicationCatalog(
    private val context: Context,
    private val userId: Int,
    private val searchKey: (InstalledApplication) -> String,
    changed: (InstalledApplicationCatalog.Snapshot) -> Unit = {},
    register: ((BroadcastReceiver, IntentFilter) -> Unit)? = null,
) : AutoCloseable {
    @Volatile private var closed = false
    private val registered = ArrayList<BroadcastReceiver>()
    @Volatile private var registrationFailure: Throwable? = null
    private val registrationComplete = java.util.concurrent.CountDownLatch(1)
    private fun checkRegistration() {
        registrationComplete.await()
        registrationFailure?.let { throw it }
    }
    private val catalog = InstalledApplicationCatalog(object : InstalledApplicationCatalog.Source {
        @Suppress("DEPRECATION")
        override fun load(): List<InstalledApplicationCatalog.Entry> {
            checkRegistration()
            return context.packageManager.getInstalledApplications(FLAGS).map(::row)
        }
        @Suppress("DEPRECATION")
        override fun find(packageName: String): InstalledApplicationCatalog.Entry? = try {
            checkRegistration()
            row(context.packageManager.getApplicationInfo(packageName, FLAGS))
        } catch (_: PackageManager.NameNotFoundException) { null }
        override fun modernModule(entry: InstalledApplicationCatalog.Entry) = ModernXposedModule.contains(File(entry.apkPath))
        private fun row(info: ApplicationInfo): InstalledApplicationCatalog.Entry {
            check(!closed) { "应用目录已关闭" }
            check(info.uid >= 0 && info.uid / 100000 == userId) { "应用目录行所属用户不匹配" }
            val pkg = info.packageName
            val label = try { info.loadLabel(context.packageManager).toString().ifBlank { pkg } }
                catch (_: android.content.res.Resources.NotFoundException) { pkg }
            val app = InstalledApplication(pkg, label.take(512),
                info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0,
                info.metaData?.getBoolean("xposedmodule", false) == true, userId)
            return InstalledApplicationCatalog.Entry(app, searchKey(app), info.publicSourceDir ?: info.sourceDir, label.take(4097))
        }
    }, changed)
    val snapshots get() = catalog.snapshots
    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val pkg = intent?.data?.schemeSpecificPart ?: return
            if (intent.action == Intent.ACTION_PACKAGE_REMOVED && intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            catalog.packageChanged(pkg)
        }
    }
    private val localeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_LOCALE_CHANGED) catalog.refresh()
        }
    }
    init {
        try {
            val registerOne = register ?: ::registerDefault
            val packageFilter = IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED)
                addAction(Intent.ACTION_PACKAGE_REPLACED); addAction(Intent.ACTION_PACKAGE_CHANGED)
                addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED); addDataScheme("package")
            }
            registerOne(packageReceiver, packageFilter); registered += packageReceiver
            registerOne(localeReceiver, IntentFilter(Intent.ACTION_LOCALE_CHANGED)); registered += localeReceiver
        } catch (error: Throwable) {
            // Return a failed but owned directory. A constructor throw would lose receivers whose
            // unregister failed; the owner must retain them for its normal explicit close path.
            registrationFailure = error
            registered.toList().forEach { receiver ->
                try { context.unregisterReceiver(receiver); registered.remove(receiver) }
                catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            }
        } finally { registrationComplete.countDown() }
    }
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerDefault(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") context.registerReceiver(receiver, filter)
    }
    fun preparedSnapshot(includeModules: Boolean = false) = catalog.preparedSnapshot(includeModules)
    fun isCurrent(expected: InstalledApplicationCatalog.Snapshot) = !closed && catalog.isCurrent(expected)
    fun prewarm() = catalog.prewarm()
    fun requestModules() = catalog.requestModules()
    fun snapshot(includeModules: Boolean = false, checkActive: () -> Unit = {}) = catalog.snapshot(includeModules, checkActive)
    override fun close() {
        closed = true
        var failure: Throwable? = null
        registered.toList().forEach { receiver ->
            try { context.unregisterReceiver(receiver); registered.remove(receiver) }
            catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
        }
        try { catalog.close() }
        catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) }
        failure?.let { throw it }
    }
    private companion object { const val FLAGS = PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.GET_META_DATA }
}
