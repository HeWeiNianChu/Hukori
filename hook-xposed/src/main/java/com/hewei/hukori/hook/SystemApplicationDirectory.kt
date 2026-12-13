package com.hewei.hukori.hook

import android.content.Context
import android.content.pm.PackageManager
import com.hewei.hukori.ipc.ApplicationDirectoryWire
import com.hewei.hukori.ipc.ApplicationDirectoryWire.ComponentKind
import android.os.Handler
import android.os.Looper
import com.hewei.hukori.model.ApplicationSetCapabilities
import com.hewei.hukori.model.InstalledApplication
import com.hewei.hukori.runtime.AndroidApplicationCatalog
import com.hewei.hukori.runtime.HukoriUserContext
import com.hewei.hukori.runtime.InstalledApplicationCatalog
import com.hewei.hukori.store.SearchIndex
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** A catalog is owned by one user for the lifetime of this runtime generation. */
internal class SystemApplicationDirectory(base: Context, private val changed: (Int, InstalledApplicationCatalog.Snapshot) -> Unit = { _, _ -> }) : AutoCloseable {
    private val contexts = HukoriUserContext(base)
    private val lifecycle = Any()
    private val catalogs = mutableMapOf<Int, CatalogOwner>()
    private val retiring = mutableSetOf<CatalogOwner>()
    private var closed = false

    private inner class CatalogOwner(val userId: Int) {
        val creation = FutureTask {
            val context = contexts.forUser(userId)
            AndroidApplicationCatalog(context, userId, { SearchIndex.fold("${it.label} ${it.packageName}") },
                { value ->
                    val current = synchronized(lifecycle) { !closed && catalogs[userId] === this }
                    if (current) changed(userId, value)
                },
                { receiver, filter -> PlatformReceiverRegistration.register(context, receiver, filter, null, Handler(Looper.getMainLooper())) }
            )
        }
        @Volatile var catalog: AndroidApplicationCatalog? = null
        var released = false
    }

    private fun forUser(userId: Int): AndroidApplicationCatalog {
        val owner = synchronized(lifecycle) {
            require(userId >= 0)
            check(!closed) { "应用目录已关闭" }
            catalogs[userId] ?: run {
                check(catalogs.size + retiring.size < MAX_CATALOGS) { "打开的用户目录过多" }
                CatalogOwner(userId).also { catalogs[userId] = it }
            }
        }
        // FutureTask guarantees one creator per user. Platform calls and waits hold no directory lock.
        owner.creation.run()
        val catalog = try { owner.creation.get() }
            catch (failure: ExecutionException) {
                synchronized(lifecycle) {
                    if (catalogs[userId] === owner) catalogs.remove(userId)
                }
                release(listOf(owner))
                throw failure.cause ?: failure
            }
        val current = synchronized(lifecycle) {
            (!closed && catalogs[userId] === owner).also { if (it) owner.catalog = catalog }
        }
        if (!current) {
            // Invalidation may have timed out while creation was still running. The creator
            // now owns completion of that retirement, including its registered receivers.
            release(listOf(owner))
            error("execution_scope_changed")
        }
        return catalog
    }
    fun indexedSnapshot(userId: Int, checkActive: () -> Unit = {}, includeModules: Boolean = false): InstalledApplicationCatalog.Snapshot {
        checkActive()
        check(Looper.myLooper() != Looper.getMainLooper()) { "应用目录不能在主线程读取" }
        val owner = forUser(userId)
        val value = owner.snapshot(includeModules, checkActive)
        checkActive()
        synchronized(lifecycle) { check(!closed && catalogs[userId]?.catalog === owner) { "execution_scope_changed" } }
        return value
    }
    fun snapshot(userId: Int, checkActive: () -> Unit = {}, includeModules: Boolean = true): List<InstalledApplication> =
        indexedSnapshot(userId, checkActive, includeModules).rows.applications

    fun isPublished(userId: Int, snapshot: InstalledApplicationCatalog.Snapshot): Boolean = synchronized(lifecycle) {
        val owner = catalogs[userId]?.catalog ?: return false
        owner.isCurrent(snapshot) && owner.snapshots.value.rows === snapshot.rows
    }

    data class Prepared(val snapshot: InstalledApplicationCatalog.Snapshot, val isCurrent: () -> Boolean)
    fun preparedSnapshot(userId: Int, includeModules: Boolean): Prepared {
        val owner = forUser(userId)
        val snapshot = owner.preparedSnapshot(includeModules)
        return Prepared(snapshot) { isPublished(userId, snapshot) }
    }
    /** Called for a single authorized package, after checking its directory publication. */
    fun componentNames(userId: Int, pkg: String, kind: ComponentKind): List<String> {
        check(Looper.myLooper() != Looper.getMainLooper()) { "组件不能在主线程读取" }
        val flags = when (kind) {
            ComponentKind.ACTIVITY -> PackageManager.GET_ACTIVITIES
            ComponentKind.SERVICE -> PackageManager.GET_SERVICES
            ComponentKind.PROCESS -> PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
                PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS
        }
        @Suppress("DEPRECATION")
        val info = contexts.forUser(userId).packageManager.getPackageInfo(pkg, flags or PackageManager.MATCH_DISABLED_COMPONENTS)
        check(info.packageName == pkg) { "组件所属包已变更" }
        val values = when (kind) {
            ComponentKind.ACTIVITY -> info.activities.orEmpty().asSequence().map { it.name }
            ComponentKind.SERVICE -> info.services.orEmpty().asSequence().map { it.name }
            ComponentKind.PROCESS -> sequenceOf(info.applicationInfo?.processName).filterNotNull() +
                info.activities.orEmpty().asSequence().map { it.processName } +
                info.services.orEmpty().asSequence().map { it.processName } +
                info.receivers.orEmpty().asSequence().map { it.processName } +
                info.providers.orEmpty().asSequence().map { it.processName }
        }
        val names = sortedSetOf<String>()
        var chars = 0
        for (name in values) {
            require(name.length in 1..ApplicationDirectoryWire.MAX_COMPONENT_LENGTH) { "组件名称超过长度限制" }
            if (names.add(name)) chars += name.length
            require(names.size <= ApplicationDirectoryWire.MAX_COMPONENT_ROWS && chars <= ApplicationDirectoryWire.MAX_COMPONENT_CHARS) { "组件列表超过预算" }
        }
        return names.toList()
    }

    /** Render only after a session has checked the package and its profile publication. */
    fun icon(userId: Int, pkg: String): ByteArray {
        check(Looper.myLooper() != Looper.getMainLooper()) { "图标不能在主线程读取" }
        val drawable = contexts.forUser(userId).packageManager.getApplicationIcon(pkg)
        val size = ApplicationDirectoryWire.ICON_SIZE
        val bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            drawable.setBounds(0, 0, size, size)
            drawable.draw(android.graphics.Canvas(bitmap))
            val output = java.io.ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.WEBP, 95, output)) { "应用图标编码失败" }
            check(output.size() in 1..ApplicationDirectoryWire.MAX_ICON_BYTES) { "应用图标超过预算" }
            return output.toByteArray()
        } finally { bitmap.recycle() }
    }

    fun prewarm(userId: Int, includeModules: Boolean = false) {
        forUser(userId).also { if (includeModules) it.requestModules() else it.prewarm() }
    }
    fun applicationInstalled(userId: Int, packageName: String, checkActive: () -> Unit = {}) =
        indexedSnapshot(userId, checkActive).rows.byPackage.containsKey(packageName)
    fun belongsToBuiltin(userId: Int, setId: String, packageName: String, checkActive: () -> Unit = {}): Boolean {
        require(ApplicationSetCapabilities.isBuiltin(setId))
        val app = indexedSnapshot(userId, checkActive, setId == ApplicationSetCapabilities.XPOSED).rows.byPackage[packageName] ?: return false
        return when (setId) {
            ApplicationSetCapabilities.ALL -> true
            ApplicationSetCapabilities.SYSTEM -> app.isSystem
            ApplicationSetCapabilities.USER -> !app.isSystem
            ApplicationSetCapabilities.XPOSED -> app.isXposedModule
            else -> false
        }
    }
    fun invalidateUser(userId: Int? = null) {
        val removed = synchronized(lifecycle) {
            val selected = if (userId == null) catalogs.values.toList().also { catalogs.clear() }
                else listOfNotNull(catalogs.remove(userId))
            retiring.addAll(selected)
            selected
        }
        release(removed)
    }

    private fun release(owners: List<CatalogOwner>) {
        var failure: Exception? = null
        for (owner in owners) {
            try {
                synchronized(owner) {
                    if (!owner.released) {
                        // A creation in flight owns any partially registered receivers until it exits.
                        val catalog = try { owner.creation.get(2, TimeUnit.SECONDS) }
                            catch (_: ExecutionException) { null }
                        catalog?.close()
                        owner.catalog = null
                        owner.released = true
                    }
                }
                synchronized(lifecycle) { retiring.remove(owner) }
            } catch (error: Exception) {
                failure?.addSuppressed(error) ?: run { failure = error }
            }
        }
        failure?.let { throw it }
    }

    override fun close() {
        val remaining = synchronized(lifecycle) {
            closed = true
            retiring.addAll(catalogs.values)
            catalogs.clear()
            retiring.toList()
        }
        release(remaining)
    }

    private companion object { const val MAX_CATALOGS = 16 }
}
