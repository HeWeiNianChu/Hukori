package com.hewei.hukori.runtime

import com.hewei.hukori.model.ApplicationSetCapabilities
import com.hewei.hukori.model.InstalledApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Collections
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** One owner per Android user/process. Only package/locale events and explicit requests schedule work. */
class InstalledApplicationCatalog(
    private val source: Source,
    private val changed: (Snapshot) -> Unit = {},
) : AutoCloseable {
    data class Entry(val application: InstalledApplication, val searchKey: String, val apkPath: String = "", val exactLabel: String = application.label)
    /** One immutable projection per published row generation. Status changes reuse it. */
    class Rows private constructor(
        val entries: List<Entry>,
        val userEntries: List<Entry>,
        val applications: List<InstalledApplication>,
        val byPackage: Map<String, InstalledApplication>,
        val builtinCounts: Map<String, Int>,
    ) {
        val publicationId = publications.incrementAndGet()

        // Bound retained result references per publication. Clearing the query reuses the sorted list.
        private val searches = object : LinkedHashMap<String, List<Entry>>(8, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Entry>>) = size > 8
        }

        fun search(query: String): List<Entry> {
            if (query.isEmpty()) return entries
            synchronized(searches) { searches[query]?.let { return it } }
            val matches = Collections.unmodifiableList(entries.filter { query in it.searchKey })
            if (query.length <= 256) synchronized(searches) { searches[query] = matches }
            return matches
        }

        companion object {
            private val publications = java.util.concurrent.atomic.AtomicLong()
            val EMPTY = fromSorted(emptyList())

            fun fromSorted(entries: List<Entry>): Rows {
                val ordered = ArrayList(entries)
                val userOnly = ArrayList<Entry>()
                val packages = HashMap<String, InstalledApplication>((ordered.size / 0.75f).toInt() + 1)
                var system = 0
                var modules = 0
                val applications = ordered.map { entry ->
                    val app = entry.application
                    require(packages.put(app.packageName, app) == null) { "应用目录含重复包名" }
                    if (app.isSystem) system++ else userOnly.add(entry)
                    if (app.isXposedModule) modules++
                    app
                }
                return Rows(Collections.unmodifiableList(ordered), Collections.unmodifiableList(userOnly),
                    Collections.unmodifiableList(applications),
                    Collections.unmodifiableMap(packages), Collections.unmodifiableMap(mapOf(
                        ApplicationSetCapabilities.ALL to ordered.size,
                        ApplicationSetCapabilities.SYSTEM to system,
                        ApplicationSetCapabilities.USER to ordered.size - system,
                        ApplicationSetCapabilities.XPOSED to modules,
                    )))
            }
        }
    }

    data class Snapshot(
        val rows: Rows = Rows.EMPTY,
        val ready: Boolean = false,
        val modulesReady: Boolean = false,
        val revision: Long = 0,
        val failure: Throwable? = null,
    ) {
        constructor(entries: List<Entry>, ready: Boolean = false, modulesReady: Boolean = false,
            revision: Long = 0, failure: Throwable? = null) : this(Rows.fromSorted(entries), ready, modulesReady, revision, failure)
        val entries: List<Entry> get() = rows.entries

        fun search(foldedQuery: String): List<Entry> =
            rows.search(foldedQuery)
    }
    interface Source {
        fun load(): List<Entry>
        /** null means NameNotFound, never a failed Binder call or an unreadable source. */
        fun find(packageName: String): Entry?
        fun modernModule(entry: Entry): Boolean
    }
    private data class Request(val modules: Boolean, val result: CompletableFuture<Snapshot>)
    private val lock = Any()
    private val mutable = MutableStateFlow(Snapshot())
    val snapshots: StateFlow<Snapshot> = mutable.asStateFlow()
    private val worker = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue(1), { job ->
        Thread(job, "hukori-app-catalog").apply { isDaemon = true }
    })
    @Volatile var notificationFailure: Throwable? = null
        private set
    private var closed = false
    private var running = false
    private var full = true
    private var modulesRequested = false
    private var revision = 0L
    private val packages = linkedSetOf<String>()
    private val requests = ArrayList<Request>()
    // These two maps belong exclusively to the worker; APKs and PackageManager objects never escape it.
    private var hasBaseline = false
    private var entries = linkedMapOf<String, Entry>()
    private val modules = HashMap<String, Boolean>()

    fun prewarm() = request(false)
    fun requestModules() = request(true)
    fun refresh() {
        val invalidated = synchronized(lock) {
            if (closed) return
            full = true
            invalidateAndSchedule()
        }
        notifyChanged(invalidated)
    }
    fun packageChanged(packageName: String) {
        val invalidated = synchronized(lock) {
            if (closed) return
            if (packages.size >= ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS) { full = true; packages.clear() }
            else packages.add(packageName)
            invalidateAndSchedule()
        }
        notifyChanged(invalidated)
    }
    private fun invalidateAndSchedule(): Snapshot {
        revision++
        val value = mutable.value.copy(ready = false, modulesReady = false, revision = revision, failure = null)
        mutable.value = value
        schedule()
        return value
    }
    /** Preparation/control code never waits for PackageManager or an APK scan. Events publish the result. */
    fun preparedSnapshot(includeModules: Boolean = false): Snapshot = synchronized(lock) {
        checkOpen()
        modulesRequested = modulesRequested || includeModules
        val value = mutable.value
        val current = !full && packages.isEmpty() && value.revision == revision
        // A failed source is retried by an event or explicit execution request, never by its own callback.
        if (value.failure == null && (!current || !value.ready || includeModules && !value.modulesReady)) schedule()
        if (current) value else value.copy(ready = false, modulesReady = false)
    }
    /** Memory-only validity probe for a prepared trigger index; never schedules or waits. */
    fun isCurrent(expected: Snapshot): Boolean {
        val current = mutable.value
        return expected.ready && current.ready && current.revision == expected.revision &&
            (!expected.modulesReady || current.modulesReady)
    }
    private fun request(includeModules: Boolean) = synchronized(lock) {
        checkOpen()
        modulesRequested = modulesRequested || includeModules
        if (!mutable.value.ready || includeModules && !mutable.value.modulesReady) schedule()
    }
    fun snapshot(includeModules: Boolean = false, checkActive: () -> Unit = {}): Snapshot {
        checkActive()
        var hit: Snapshot? = null
        val future = synchronized(lock) {
            checkOpen()
            val value = mutable.value
            if (!full && packages.isEmpty() && value.revision == revision && value.ready && (!includeModules || value.modulesReady)) {
                hit = value
                null
            } else {
                require(requests.size < 128) { "应用目录请求过多" }
                modulesRequested = modulesRequested || includeModules
                CompletableFuture<Snapshot>().also { requests += Request(includeModules, it); schedule() }
            }
        }
        if (future == null) {
            checkActive()
            return checkNotNull(hit)
        }
        try {
            return future.get().also { checkActive(); synchronized(lock) { checkOpen() } }
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } finally {
            synchronized(lock) { requests.removeAll { it.result === future } }
        }
    }
    private fun checkOpen() = check(!closed) { "应用目录已关闭" }
    private fun schedule() {
        if (running) return
        running = true
        worker.execute(::drain)
    }
    private fun drain() {
        while (true) {
            val work = synchronized(lock) {
                if (closed) { running = false; return }
                val result = Triple(full, packages.toList(), revision)
                full = false; packages.clear()
                result
            }
            var readingModules = false
            try {
                val changedRows = work.first || !hasBaseline || work.second.isNotEmpty()
                if (work.first || !hasBaseline) {
                    val loaded = source.load()
                    require(loaded.size <= ApplicationSetCapabilities.MAX_INSTALLED_APPLICATIONS) { "已安装应用数量超过目录上限" }
                    require(loaded.map { it.application.packageName }.distinct().size == loaded.size) { "应用目录含重复包名" }
                    entries = loaded.associateByTo(linkedMapOf()) { it.application.packageName }
                    modules.clear()
                    hasBaseline = true
                } else work.second.forEach { pkg ->
                    synchronized(lock) { checkOpen() }
                    val entry = source.find(pkg)
                    if (entry == null) entries.remove(pkg) else entries[pkg] = entry
                    modules.remove(pkg)
                }
                // Publish usable labels first. Modern module discovery does not delay ordinary pickers.
                if (changedRows) publish(work.third, modulesReady = modules.size == entries.size)
                if (modules.size < entries.size && synchronized(lock) { modulesRequested && !closed }) {
                    readingModules = true
                    entries.forEach { (pkg, entry) ->
                        synchronized(lock) { checkOpen() }
                        if (pkg !in modules) modules[pkg] = entry.application.isXposedModule || source.modernModule(entry)
                    }
                    publish(work.third, modulesReady = true)
                }
                synchronized(lock) {
                    if (closed) { running = false; return }
                    if (full || packages.isNotEmpty() || modulesRequested && !mutable.value.modulesReady) return@synchronized
                    val value = mutable.value
                    requests.forEach { it.result.complete(value) }; requests.clear()
                    running = false
                    return
                }
            } catch (error: Throwable) {
                if (!readingModules) hasBaseline = false
                val failed = synchronized(lock) {
                    if (closed) { running = false; return }
                    mutable.value.copy(ready = readingModules && mutable.value.ready, modulesReady = false, failure = error, revision = work.third).also {
                        mutable.value = it
                        requests.forEach { request -> request.result.completeExceptionally(error) }; requests.clear()
                    }
                }
                notifyChanged(failed)
                synchronized(lock) {
                    // A request can join after failure publication while the consumer callback
                    // is still running. That explicit request owns a new attempt; do not leave
                    // its future queued after the worker exits. Notifications alone never retry.
                    if (full || packages.isNotEmpty() || requests.isNotEmpty()) return@synchronized
                    running = false
                    return
                }
            }
        }
    }
    private fun publish(expected: Long, modulesReady: Boolean) {
        // Only the catalog worker mutates these maps. Sort and index outside the event lock.
        val sorted = entries.values.map { entry ->
            val module = modules[entry.application.packageName]
            if (module == null || module == entry.application.isXposedModule) entry
            else entry.copy(application = entry.application.copy(isXposedModule = module))
        }.sortedWith(compareBy({ it.searchKey }, { it.application.packageName }))
        val candidate = Snapshot(sorted, true, modulesReady, expected)
        val value = synchronized(lock) {
            if (closed || revision != expected) return
            candidate.also { snapshot ->
                mutable.value = snapshot
                requests.removeAll { request ->
                    if (!request.modules || modulesReady) { request.result.complete(snapshot); true } else false
                }
            }
        }
        notifyChanged(value)
    }
    private fun notifyChanged(value: Snapshot) {
        // A consumer failure must neither corrupt the directory nor strand the owned worker.
        notificationFailure = runCatching { changed(value) }.exceptionOrNull()
    }
    override fun close() {
        synchronized(lock) {
            closed = true
            packages.clear()
            requests.forEach { it.result.completeExceptionally(IllegalStateException("应用目录已关闭")) }; requests.clear()
            mutable.value = Snapshot()
        }
        worker.shutdown()
        // No interruption of a borrowed Binder call; retain ownership until the worker has really exited.
        check(worker.awaitTermination(2, TimeUnit.SECONDS)) { "应用目录任务仍在退出" }
        entries.clear(); modules.clear()
    }
}
