package com.hewei.hukori.data

import android.os.Binder
import android.os.DeadObjectException
import android.os.Process
import com.hewei.hukori.ipc.ApplicationDirectoryWire
import com.hewei.hukori.ipc.ApplicationDirectoryWire.Profile
import com.hewei.hukori.ipc.IHukoriApplicationDirectory
import com.hewei.hukori.ipc.IHukoriDirectoryObserver
import com.hewei.hukori.ipc.IHukoriRuntime
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.runtime.InstalledApplicationCatalog
import com.hewei.hukori.runtime.InstalledApplicationCatalog.Snapshot
import com.hewei.hukori.store.SearchIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

internal typealias ApplicationCatalogEntry = InstalledApplicationCatalog.Entry

/** A picker reads immutable rows from the authenticated system connection. Drafts have their own owner. */
internal class ApplicationDirectory(private val ownerUser: Int) : AutoCloseable {
    private val lock = Any()
    private val offline = Snapshot(failure = IllegalStateException("系统应用目录暂不可用"))
    private val ownerRows = MutableStateFlow(offline)
    private val roster = MutableStateFlow<ApplicationDirectoryWire.Scope?>(null)
    val snapshots = ownerRows.asStateFlow()
    val profiles = roster.asStateFlow()
    private var ownerModulesRequested = false
    private var active: Connection? = null
    private var closed = false
    private val iconDispatcher = Dispatchers.IO.limitedParallelism(2)
    private data class IconKey(val profile: Profile, val revision: Long, val pkg: String)

    private class Slot(val profile: Profile, val state: MutableStateFlow<Snapshot>) {
        var epoch = 0L
        var pending = true
        var modules = false

        fun requestModules() {
            if (modules) return
            modules = true
            // A base page can already include the shared server-side module index.
            // Preserve pending invalidation, but do not refresh a complete snapshot.
            val snapshot = state.value
            if (!snapshot.ready || !snapshot.modulesReady) pending = true
        }
    }

    fun connection() = Connection()

    inner class Connection {
        private val wake = Channel<Unit>(Channel.CONFLATED)
        // One connection owns at most 512 KiB of previews across all its profiles.
        private val icons = object : android.util.LruCache<IconKey, ByteArray>(512 * 1024) {
            override fun sizeOf(key: IconKey, value: ByteArray) = value.size
        }
        private val slots = linkedMapOf<Long, Slot>()
        private var refreshScope = true
        private var scopeEpoch = 0L
        private var remote: IHukoriApplicationDirectory? = null
        private var worker: Job? = null
        private val observer = object : IHukoriDirectoryObserver.Stub() {
            override fun onInvalidated(userSerial: Long) {
                if (Binder.getCallingUid() != Process.SYSTEM_UID) return
                synchronized(lock) {
                    if (active !== this@Connection) return
                    if (userSerial == ApplicationDirectoryWire.SCOPE_CHANGED) {
                        scopeEpoch++
                        refreshScope = true
                        roster.value = null
                        slots.values.forEach { invalidate(it) }
                    } else slots[userSerial]?.let { invalidate(it) } ?: return
                    wake.trySend(Unit)
                }
            }
        }

        private fun invalidate(slot: Slot) {
            icons.snapshot().keys.filter { it.profile == slot.profile }.forEach(icons::remove)
            slot.epoch++
            slot.pending = true
            slot.state.value = Snapshot()
        }

        fun activate() = synchronized(lock) {
            check(!closed)
            active?.deactivate()
            active = this
            ownerRows.value = Snapshot()
        }

        fun deactivate() = synchronized(lock) {
            if (active === this) {
                active = null
                roster.value = null
                ownerRows.value = offline
            }
            slots.values.filter { it.state !== ownerRows }.forEach { it.state.value = offline }
            icons.evictAll()
            wake.close()
        }

        /** Runs on the repository startup worker after unlock, once for this runtime connection. */
        fun attach(endpoint: IHukoriRuntime) {
            synchronized(lock) { if (active !== this || remote != null) return }
            try {
                check(endpoint.protocolVersion >= Protocol.APPLICATION_DIRECTORY_VERSION) { "系统模块版本不支持应用目录" }
                val opened = checkNotNull(endpoint.openApplicationDirectory(observer)) { "系统应用目录暂不可用" }
                val accepted = synchronized(lock) {
                    if (active !== this || remote != null) false else {
                        remote = opened
                        worker = CoroutineScope(Dispatchers.IO).launch { for (event in wake) drain(opened) }
                        wake.trySend(Unit)
                        true
                    }
                }
                if (!accepted) opened.close()
            } catch (failure: Exception) {
                synchronized(lock) { if (active === this) ownerRows.value = Snapshot(failure = failure) }
                throw failure
            }
        }

        private fun drain(endpoint: IHukoriApplicationDirectory) {
            val scopeAt = synchronized(lock) {
                if (active !== this) return
                if (refreshScope) scopeEpoch.also { refreshScope = false } else null
            }
            if (scopeAt != null) {
                try {
                    val value = ApplicationDirectoryWire.decodeProfiles(endpoint.profiles())
                    check(value.owner.userId == ownerUser) { "应用目录的管理用户不匹配" }
                    synchronized(lock) {
                        if (active !== this || scopeAt != scopeEpoch) return
                        slots.values.removeAll { slot -> (slot.profile !in value.profiles).also { if (it) slot.state.value = offline } }
                        slots.getOrPut(value.owner.serial) { Slot(value.owner, ownerRows) }.also {
                            if (ownerModulesRequested) it.requestModules()
                        }
                        roster.value = value
                    }
                } catch (failure: Exception) {
                    synchronized(lock) { if (active === this && scopeAt == scopeEpoch) {
                        roster.value = null
                        slots.values.forEach { it.state.value = Snapshot(failure = failure) }
                        ownerRows.value = Snapshot(failure = failure)
                    } }
                    return
                }
            }
            // Drain only explicit requests or invalidations. A failed read waits for another real event.
            val restarted = mutableSetOf<Long>()
            while (true) {
                val request = synchronized(lock) {
                    if (active !== this || refreshScope || roster.value == null) return
                    val slot = slots.values.firstOrNull { it.pending } ?: return
                    slot.pending = false
                    Triple(slot, slot.epoch, slot.modules)
                }
                val (slot, epoch, modules) = request
                fun current() = active === this && slots[slot.profile.serial] === slot && slot.epoch == epoch
                try {
                    val rows = ArrayList<ApplicationCatalogEntry>()
                    var revision = ApplicationDirectoryWire.FIRST
                    var stale = false
                    do {
                        if (!synchronized(lock) { current() }) break
                        val payload = endpoint.page(slot.profile.serial, revision, rows.size, "", modules)
                        if (payload.getBoolean("stale")) { stale = true; break }
                        val page = ApplicationDirectoryWire.decodePage(payload, slot.profile, revision, rows.size)
                        revision = page.revision
                        for (app in page.applications) rows.add(ApplicationCatalogEntry(app, SearchIndex.fold("${app.label} ${app.packageName}")))
                        val complete = rows.size == page.total
                        if (complete || rows.size == ApplicationDirectoryWire.PAGE_SIZE) {
                            val snapshot = Snapshot(rows, ready = complete, modulesReady = complete && page.modulesReady, revision = revision)
                            synchronized(lock) { if (current()) slot.state.value = snapshot }
                        }
                    } while (!complete)
                    if (stale) synchronized(lock) {
                        if (current()) {
                            invalidate(slot)
                            if (!restarted.add(slot.profile.serial)) {
                                slot.pending = false
                                slot.state.value = Snapshot(failure = IllegalStateException("应用目录持续变更，请重新打开或等待变更完成"))
                            }
                        }
                    }
                } catch (failure: Exception) {
                    synchronized(lock) { if (current()) slot.state.value = Snapshot(failure = failure) }
                }
            }
        }

        fun view(profile: Profile, modules: Boolean): StateFlow<Snapshot> = synchronized(lock) {
            check(active === this && profile in roster.value?.profiles.orEmpty()) { "所选用户的目录不可用" }
            val slot = slots.getOrPut(profile.serial) { Slot(profile, MutableStateFlow(Snapshot())) }
            if (slot.state.value.failure != null) invalidate(slot)
            if (modules) slot.requestModules()
            if (slot.pending) wake.trySend(Unit)
            slot.state.asStateFlow()
        }

        fun requestOwner(modules: Boolean) = synchronized(lock) {
            if (active !== this) return@synchronized
            val scope = roster.value
            if (scope == null) {
                if (!refreshScope) scopeEpoch++
                refreshScope = true
                if (ownerRows.value.failure != null) ownerRows.value = Snapshot()
                wake.trySend(Unit)
            } else view(scope.owner, modules)
        }

        /** Search all rows in the same publication as the first visible page. */
        suspend fun search(profile: Profile, query: String, revision: Long): List<ApplicationCatalogEntry> = withContext(Dispatchers.IO) {
            val (slot, epoch, endpoint) = synchronized(lock) {
                val slot = slots[profile.serial] ?: return@withContext emptyList()
                if (active !== this@Connection || slot.profile != profile || profile !in roster.value?.profiles.orEmpty()) return@withContext emptyList()
                Triple(slot, slot.epoch, remote ?: return@withContext emptyList())
            }
            val rows = ArrayList<ApplicationCatalogEntry>()
            do {
                currentCoroutineContext().ensureActive()
                if (!synchronized(lock) { active === this@Connection && slots[profile.serial] === slot && slot.epoch == epoch }) return@withContext emptyList()
                val payload = endpoint.page(profile.serial, revision, rows.size, query, false)
                if (payload.getBoolean("stale")) return@withContext emptyList()
                val page = ApplicationDirectoryWire.decodePage(payload, profile, revision, rows.size)
                page.applications.mapTo(rows) { app -> ApplicationCatalogEntry(app, SearchIndex.fold("${app.label} ${app.packageName}")) }
            } while (rows.size < page.total)
            currentCoroutineContext().ensureActive()
            synchronized(lock) { if (active === this@Connection && slots[profile.serial] === slot && slot.epoch == epoch) rows else emptyList() }
        }

        suspend fun components(profile: Profile, pkg: String, revision: Long, kind: ApplicationDirectoryWire.ComponentKind): List<String> = withContext(Dispatchers.IO) {
            val (slot, epoch, endpoint) = synchronized(lock) {
                val slot = checkNotNull(slots[profile.serial]) { "应用目录尚未就绪" }
                check(active === this@Connection && slot.profile == profile && profile in roster.value?.profiles.orEmpty()) { "所选资料已变更" }
                Triple(slot, slot.epoch, checkNotNull(remote))
            }
            fun current() = synchronized(lock) {
                active === this@Connection && slots[profile.serial] === slot && slot.epoch == epoch && slot.state.value.revision == revision
            }
            val names = mutableListOf<String>()
            var total: Int? = null
            do {
                currentCoroutineContext().ensureActive()
                check(current()) { "应用目录已变更" }
                val page = endpoint.components(profile.serial, revision, pkg, kind.code, names.size)
                val count = ApplicationDirectoryWire.appendComponents(page, revision, names)
                check(total == null || total == count) { "组件数量已变更" }
                total = count
            } while (names.size < count)
            currentCoroutineContext().ensureActive()
            check(current()) { "应用目录已变更" }
            names
        }

        suspend fun icon(profile: Profile, pkg: String, revision: Long): ByteArray = withContext(iconDispatcher) {
            val key = IconKey(profile, revision, pkg)
            fun current(slot: Slot): Boolean = active === this@Connection && slots[profile.serial] === slot &&
                slot.profile == profile && profile in roster.value?.profiles.orEmpty() && slot.state.value.revision == revision
            val (slot, epoch, endpoint) = synchronized(lock) {
                val slot = checkNotNull(slots[profile.serial]) { "应用目录尚未就绪" }
                check(current(slot)) { "所选资料已变更" }
                icons.get(key)?.let { return@withContext it }
                Triple(slot, slot.epoch, checkNotNull(remote))
            }
            val bytes = endpoint.icon(profile.serial, revision, pkg)
            require(bytes.size in 1..ApplicationDirectoryWire.MAX_ICON_BYTES) { "应用图标大小无效" }
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                check(current(slot) && slot.epoch == epoch) { "所选资料已变更" }
                icons.put(key, bytes)
            }
            bytes
        }

        fun release() {
            deactivate()
            val job = synchronized(lock) { worker }
            if (job != null) runBlocking { withTimeout(2000) { job.join() } }
            val target = synchronized(lock) { remote }
            try { target?.close() } catch (_: DeadObjectException) { /* Runtime already exited. */ }
            synchronized(lock) { slots.clear(); remote = null; worker = null }
        }
    }

    fun view(profile: Profile, modules: Boolean = false) = synchronized(lock) {
        if (profile !in roster.value?.profiles.orEmpty()) MutableStateFlow(offline).asStateFlow()
        else active?.view(profile, modules) ?: MutableStateFlow(offline).asStateFlow()
    }

    suspend fun search(profile: Profile, query: String, revision: Long): List<ApplicationCatalogEntry> {
        if (query.isEmpty() || query.length > ApplicationDirectoryWire.MAX_QUERY) return emptyList()
        return synchronized(lock) { active }?.search(profile, query, revision).orEmpty()
    }

    suspend fun components(profile: Profile, pkg: String, revision: Long, kind: ApplicationDirectoryWire.ComponentKind): List<String> {
        val connection = synchronized(lock) { checkNotNull(active) { "系统应用目录暂不可用" } }
        return connection.components(profile, pkg, revision, kind)
    }

    suspend fun icon(profile: Profile, pkg: String, revision: Long): ByteArray {
        val connection = synchronized(lock) { checkNotNull(active) { "系统应用目录暂不可用" } }
        return connection.icon(profile, pkg, revision)
    }

    /** Explicit page entry retries failures; ordinary flow updates never schedule retries. */
    fun request(modules: Boolean = false) = synchronized(lock) {
        if (modules) ownerModulesRequested = true
        active?.requestOwner(ownerModulesRequested)
        Unit
    }
    suspend fun snapshot(): List<ApplicationCatalogEntry> {
        val result = snapshots.first { it.ready || it.failure != null }
        result.failure?.let { throw it }
        return result.entries
    }

    override fun close() = synchronized(lock) { closed = true; active?.deactivate(); Unit }
}
