package com.hewei.hukori.hook

import android.content.Context
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** One module-owned writer. No Binder, PM or window work is executed on it. */
internal class SystemClipboardHistoryService(
    private val context: Context,
    private val loader: ClassLoader,
    private val directory: (Int) -> File,
    private val activeUser: () -> Int,
    private val changed: (Int, Long) -> Unit,
    private val captureChanged: () -> Unit,
    private val applicationPackages: (Collection<String>, Int, Int, () -> Unit) -> List<String>,
    private val report: (Throwable) -> Unit,
) : AutoCloseable {
    private val listeners = ConcurrentHashMap<Int, java.util.concurrent.CopyOnWriteArrayList<(Long) -> Unit>>()
    fun observe(user: Int, changed: (Long) -> Unit): AutoCloseable = synchronized(lifecycle) {
        check(!closing.get() && user == selectedUser) { "剪贴板服务已关闭或用户已切换" }
        val rows = listeners.computeIfAbsent(user) { java.util.concurrent.CopyOnWriteArrayList() }
        require(rows.size < 32) { "剪贴板监听数量过多" }
        rows.add(changed)
        AutoCloseable { synchronized(lifecycle) { rows.remove(changed); if (rows.isEmpty()) listeners.remove(user, rows) } }
    }
    private val closing = AtomicBoolean()
    private val lifecycle = Any()
    private val epoch = AtomicLong()
    @Volatile private var transitioning = false
    private var switchQueued = false
    @Volatile private var selectedUser = activeUser()
    @Volatile private var closeAttempt: CompletableFuture<Unit>? = null
    private val mediaSlots = Semaphore(128)
    private val slots = Semaphore(128)
    private val capturedBytes = AtomicLong()
    private val imageCleanupNeeded = AtomicBoolean()
    private val imageCleanupQueued = AtomicBoolean()
    val droppedCaptures = AtomicLong()
    private val histories = HashMap<Int, GlobalClipboardHistory>()
    private val snapshots = ConcurrentHashMap<Int, GlobalClipboardHotIndex>()
    private val configs = ConcurrentHashMap<Int, GlobalClipboardSettings>()
    private val failures = ConcurrentHashMap<Int, Throwable>()
    private val flushes = HashMap<Int, ScheduledFuture<*>>()
    private val writer = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "hukori-clipboard-writer").apply { isDaemon = true; uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> report(error) } }
    }.apply { removeOnCancelPolicy = true; setExecuteExistingDelayedTasksAfterShutdownPolicy(false) }
    private val media = ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, ArrayBlockingQueue(129),
        { runnable -> Thread(runnable, "hukori-clipboard-capture").apply { isDaemon = true; uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, failure -> report(failure) } } }).apply { allowCoreThreadTimeOut(true) }
    private val services = ArrayList<SystemControlAccess.Service>() // media worker only
    private val access = SystemControlAccess(loader)
    private var uriAccess: ClipboardHistoryUriAccess? = null // media worker only
    private fun imageSource(user: Int, uid: Int, uri: String, importer: ClipboardHistoryImages): ClipboardHistoryImages.Imported? {
        fun importImage(source: android.net.Uri): ClipboardHistoryImages.Imported? {
            val type = scoped(user).contentResolver.getType(source)
            return if (type?.startsWith("image/") == true) importer.import(source.toString()) else null
        }
        // A captured file URI is supplied by an arbitrary writer; system_server must
        // not turn it into permission to read a private local file. Inline bytes
        // need no platform grant and still pass the bounded image decoder.
        if (uri.startsWith("data:image/")) return importer.import(uri)
        require(uri.startsWith("content://")) { "剪贴板图片来源缺少可验证的只读授权" }
        val previous = uriAccess
        if (previous != null && !previous.valid) {
            previous.close()
            uriAccess = null
        }
        val grants = uriAccess ?: ClipboardHistoryUriAccess(loader, context.packageName).also { uriAccess = it }
        return grants.read(uri, uid, ::importImage)
    }
    private val tasks by lazy {
        val activity = access.service("activity", "android.app.IActivityManager").also(services::add)
        ApplicationTaskAccess(access, activity) { it.also(services::add) }
    }
    private val names = object : LinkedHashMap<Pair<Int, String>, Pair<Long, String>>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Int, String>, Pair<Long, String>>?) = size > 64
    }
    @Volatile private var cachedNames: Map<Pair<Int, String>, Pair<Long, String>> = emptyMap()
    private fun clearNames() { names.clear(); cachedNames = emptyMap() }
    private fun cachedName(user: Int, pkg: String): String = cachedNames[user to pkg]
        ?.takeIf { android.os.SystemClock.elapsedRealtime() - it.first < 300000 }?.second.orEmpty()
    private data class SelfWrite(val user: Int, val entry: String?, val policy: String,
        val expires: Long, val hash: String?)
    private val selfWrites = ConcurrentHashMap<String, SelfWrite>()
    private val applied = ConcurrentHashMap<Int, Pair<String, String>>()
    @Volatile private var commitAccess: ClipboardCommitAccess? = null
    fun attachCommitAccess(access: ClipboardCommitAccess): AutoCloseable {
        check(commitAccess == null) { "剪贴板提交来源重复" }
        commitAccess = access
        return AutoCloseable { access.close(); if (commitAccess === access) commitAccess = null }
    }
    fun appliedToken(user: Int, entry: String): String? = applied[user]?.takeIf { it.first == entry }?.second
    fun replaceCurrent(user: Int, calls: ClipboardCalls, expectedToken: String,
        replacement: android.content.ClipData?, token: RunToken? = null): Boolean {
        val source = commitAccess ?: throw CapabilityUnavailable("剪贴板提交来源未启用，无法原子回写")
        return calls.replaceCurrent(source, expectedToken, replacement) {
            token?.check()
            check(!closing.get() && !transitioning && user == selectedUser) { "clipboard_user_unavailable" }
        }
    }
    fun mayBeApplied(user: Int, entry: String) = applied[user]?.first == entry
    fun isApplied(user: Int, entry: String, clip: android.content.ClipData?): Boolean {
        val current = applied[user] ?: return false
        return current.first == entry && current.second == clip?.description?.extras?.getString(ClipboardHistoryCapture.SELF_WRITE_KEY)
    }

    fun markWrite(user: Int, clip: android.content.ClipData, entry: String? = null, policy: String = "FOLLOW_SETTING"): String {
        // Marking a write must not narrow the existing system write/restore contract.
        // Large clips can be written even when history capture rejects their body.
        val hash = runCatching { ClipboardHistoryCapture.snapshot(clip)?.entry("")?.contentHash }.getOrNull()
        val id = java.util.UUID.randomUUID().toString()
        synchronized(selfWrites) {
            check(!closing.get() && !transitioning && user == selectedUser) { "clipboard_user_unavailable" }
            val now = android.os.SystemClock.elapsedRealtime()
            selfWrites.entries.removeIf { it.value.expires < now }
            check(selfWrites.size < 128) { "clipboard_write_busy" }
            selfWrites[id] = SelfWrite(user, entry, policy, now + 2000, hash)
            // This is only a candidate: isApplied must confirm the actual clip token.
            // Reserve it before submission so a late Binder return cannot resurrect
            // a candidate already invalidated by a subsequent external capture.
            if (entry != null) applied[user] = entry to id
        }
        clip.description.extras = (clip.description.extras?.let { android.os.PersistableBundle(it) }
            ?: android.os.PersistableBundle()).apply { putString(ClipboardHistoryCapture.SELF_WRITE_KEY, id) }
        return id
    }
    fun forgetWrite(id: String) {
        synchronized(selfWrites) {
            val write = selfWrites.remove(id)
            if (write?.entry != null) applied.remove(write.user, write.entry to id)
        }
    }
    fun invalidatePackages() { mediaWork { clearNames() } }
    fun iconContext(user: Int): Context {
        check(user == selectedUser && !closing.get() && !transitioning)
        return scoped(user)
    }
    private fun scoped(user: Int) = access.context(context, user)
    private fun images(user: Int) = ClipboardHistoryImages(scoped(user), File(directory(user), "clipboard/blobs"))
    private fun name(user: Int, pkg: String): String {
        if (pkg.isEmpty()) return ""
        val key = user to pkg
        val now = android.os.SystemClock.elapsedRealtime()
        names[key]?.takeIf { now - it.first < 300000 }?.let { return it.second }
        val label = runCatching {
            val pm = scoped(user).packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().take(256)
        }.getOrDefault("")
        names[key] = now to label
        cachedNames = names.toMap()
        return label
    }

    private fun <T> mediaWork(action: () -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        synchronized(lifecycle) {
            if (closing.get() || transitioning || !mediaSlots.tryAcquire()) {
                result.completeExceptionally(CapabilityUnavailable("剪贴板图片队列忙碌或正在退出"))
                return result
            }
            try {
                media.execute {
                    try { if (!result.isCancelled) result.complete(action()) }
                    catch (failure: Throwable) { result.completeExceptionally(failure) }
                    finally { mediaSlots.release(); scheduleImageCleanup() }
                }
            } catch (failure: Throwable) { mediaSlots.release(); result.completeExceptionally(failure) }
        }
        return result
    }

    /** Coalesce real mutation/completion events; no timer or state polling is involved. */
    private fun scheduleImageCleanup() {
        synchronized(lifecycle) {
            if (closing.get() || transitioning || !imageCleanupNeeded.get() ||
                !imageCleanupQueued.compareAndSet(false, true)) return
            if (!mediaSlots.tryAcquire()) { imageCleanupQueued.set(false); return }
            val selected = selectedUser
            val stamp = epoch.get()
            imageCleanupNeeded.set(false)
            try {
                media.execute {
                    var completed = false
                    try { collectImages(selected, stamp); completed = true }
                    catch (failure: Throwable) { imageCleanupNeeded.set(true); report(failure) }
                    finally {
                        mediaSlots.release()
                        imageCleanupQueued.set(false)
                        // Drain mutations received during this collection. A failure waits
                        // for a new external event instead of retrying itself indefinitely.
                        if (completed) scheduleImageCleanup()
                    }
                }
            } catch (failure: Throwable) {
                mediaSlots.release(); imageCleanupQueued.set(false); imageCleanupNeeded.set(true)
                report(failure)
            }
        }
    }

    data class CaptureDispatch(
        val event: Map<String, kotlinx.serialization.json.JsonElement>,
        val completion: CompletableFuture<Map<String, kotlinx.serialization.json.JsonElement>>,
    )

    /** Event fields available now, plus independently owned background history work. */
    fun captured(user: Int, capture: ClipboardHistoryCapture?, source: String,
        writeToken: String = capture?.selfWrite.orEmpty(), sensitive: Boolean = capture?.sensitive == true,
        sourceUid: Int = -1,
    ): CaptureDispatch {
        val bytes = capture?.bytes?.toLong() ?: 0L
        val stamp = epoch.get()
        // Recognize the unguessable, one-use token before either bounded queue can
        // refuse the event. Digest verification still happens off the clipboard lock.
        // An overload must never turn our own write into a new automation loop.
        val candidate = synchronized(selfWrites) {
            val candidate = selfWrites[writeToken]?.takeIf {
                it.user == user && it.expires >= android.os.SystemClock.elapsedRealtime() && selfWrites.remove(writeToken, it)
            }
            if (candidate?.entry != null && user == selectedUser && !closing.get() && !transitioning) {
                applied[user] = candidate.entry to writeToken
            } else applied.remove(user)
            candidate
        }
        val config = settings(user)
        val base: Map<String, kotlinx.serialization.json.JsonElement> = mapOf("sourceAppName" to kotlinx.serialization.json.JsonPrimitive(""),
            "foregroundPackage" to kotlinx.serialization.json.JsonPrimitive(""),
            "foregroundAppName" to kotlinx.serialization.json.JsonPrimitive(""),
            "historyEntryId" to kotlinx.serialization.json.JsonPrimitive(""),
            "sensitive" to kotlinx.serialization.json.JsonPrimitive(sensitive),
            "historySelfWrite" to kotlinx.serialization.json.JsonPrimitive(candidate != null && !config.emitSelfWrites))
        // Only already known identities can be associated without waiting. Unknown enrichment
        // stays empty; it must not invent a historical ID that deduplication may replace.
        val known = candidate?.entry?.let { snapshots[user]?.snapshot()?.byId?.get(it) }
        val event = base + mapOf(
            "sourceAppName" to kotlinx.serialization.json.JsonPrimitive(known?.sourceAppName ?: cachedName(user, source)),
            "foregroundPackage" to kotlinx.serialization.json.JsonPrimitive(known?.foregroundPackage.orEmpty()),
            "foregroundAppName" to kotlinx.serialization.json.JsonPrimitive(known?.foregroundAppName.orEmpty()),
            "historyEntryId" to kotlinx.serialization.json.JsonPrimitive(known?.id.orEmpty()),
        )
        if (capture == null || user != selectedUser || closing.get()) return CaptureDispatch(event, CompletableFuture.completedFuture(event))
        if (capturedBytes.addAndGet(bytes) > GlobalClipboardLimits.HOT_BYTES) {
            capturedBytes.addAndGet(-bytes)
            droppedCaptures.incrementAndGet()
            return CaptureDispatch(event, CompletableFuture.completedFuture(event))
        }
        var fallback = base
        val completion = mediaWork {
            check(stamp == epoch.get() && user == selectedUser) { "clipboard_stale_capture" }
            val entry = capture.entry(source)
            val self = candidate?.takeIf { it.hash == entry.contentHash }
            if (candidate?.entry != null && self == null) applied.remove(user, candidate.entry to writeToken)
            fallback = base + mapOf("historyEntryId" to kotlinx.serialization.json.JsonPrimitive(self?.entry.orEmpty()),
                "historySelfWrite" to kotlinx.serialization.json.JsonPrimitive(self != null && !config.emitSelfWrites))
            val ignored = config.ignoredPackages + applicationPackages(config.ignoredApplicationSetIds, user, 256) {
                check(stamp == epoch.get() && !closing.get())
            }
            val sourceName = name(user, source)
            // One event-triggered lookup on the media worker. Never take WM/ATM locks
            // from ClipboardService's lock; unknown / other-user foreground stays empty.
            val foreground = runCatching { tasks.foreground() }.getOrNull()
                ?.takeIf { it.user == user && stamp == epoch.get() }?.component?.packageName.orEmpty()
            val foregroundName = name(user, foreground)
            var row: GlobalClipboardEntry? = null
            if (self?.entry != null) row = submitAt(user, stamp) { it.copied(self.entry, capture.capturedAt) }.get()
            else if (self?.policy != "SKIP" && (config.autoCapture || self?.policy == "RECORD") &&
                (!capture.sensitive || config.recordSensitive) && source !in ignored) {
                val named = entry.copy(sourceAppName = sourceName, foregroundPackage = foreground,
                    foregroundAppName = foregroundName)
                val hasImages = named.mimeTypes.any { it.startsWith("image/") } &&
                    (named.uri != null || named.items.any { it.uri != null })
                if (!hasImages || config.captureImages) {
                    row = try {
                        val persisted = if (hasImages) importImages(user, named, sourceUid) else named
                        submitAt(user, stamp) { it.add(persisted).entry }.get()
                    } finally {
                        // Also reclaim files from an import that only partially succeeded.
                        if (hasImages) { imageCleanupNeeded.set(true); scheduleImageCleanup() }
                    }
                }
            }
            base + mapOf("sourceAppName" to kotlinx.serialization.json.JsonPrimitive(row?.sourceAppName ?: sourceName),
                "foregroundPackage" to kotlinx.serialization.json.JsonPrimitive(row?.foregroundPackage ?: foreground),
                "foregroundAppName" to kotlinx.serialization.json.JsonPrimitive(row?.foregroundAppName ?: foregroundName),
                "historyEntryId" to kotlinx.serialization.json.JsonPrimitive(row?.id.orEmpty()),
                "historySelfWrite" to kotlinx.serialization.json.JsonPrimitive(self != null && !config.emitSelfWrites))
        }.handle { value, failure ->
            capturedBytes.addAndGet(-bytes)
            if (failure != null) { droppedCaptures.incrementAndGet(); report(failure) }
            value ?: fallback
        }
        return CaptureDispatch(event, completion)
    }

    private fun importImages(user: Int, row: GlobalClipboardEntry, sourceUid: Int): GlobalClipboardEntry {
        val importer = images(user)
        val imported = LinkedHashMap<String, ClipboardHistoryImages.Imported>()
        val inspected = HashMap<String, String>()
        fun image(uri: String?): String? = uri?.let { source ->
            inspected.getOrPut(source) {
                imageSource(user, sourceUid, source, importer)?.let { value ->
                    imported[source] = value
                    value.name
                } ?: source
            }
        }
        val uri = image(row.uri)
        val items = row.items.map { item -> item.copy(uri = image(item.uri)) }
        val first = imported.values.firstOrNull()
        check(row.kind != GlobalClipboardEntryKind.IMAGE || first != null) { "剪贴板图片来源未提供可读取的图片格式" }
        return row.copy(uri = uri, items = items, images = imported.values.distinctBy { it.name }.map { it.metadata() },
            imageWidth = first?.width ?: 0, imageHeight = first?.height ?: 0,
            imageBytes = imported.values.distinctBy { it.name }.sumOf { it.bytes },
            contentHash = GlobalClipboardEntry.hash(row.kind, row.text, row.htmlText, uri, row.mimeTypes, items))
    }

    fun addImage(user: Int, source: String, label: String, pinned: Boolean, origin: String,
        deduplicate: Boolean? = null): CompletableFuture<GlobalClipboardHistory.Added> {
        val stamp = epoch.get()
        return mediaWork {
            check(stamp == epoch.get() && user == selectedUser)
            try {
                val image = images(user).import(source)
                val row = GlobalClipboardEntry(seq = 0, kind = GlobalClipboardEntryKind.IMAGE,
                    uri = image.name, mimeTypes = listOf(image.mimeType), images = listOf(image.metadata()),
                    label = label, pinned = pinned, origin = origin, createdAt = System.currentTimeMillis(),
                    imageWidth = image.width, imageHeight = image.height, imageBytes = image.bytes)
                submitAt(user, stamp) { it.add(row, deduplicate ?: it.settings.automaticDeduplication) }.get()
            } finally { imageCleanupNeeded.set(true); scheduleImageCleanup() }
        }
    }

    /** This runs on the media lane, so no in-flight import can be collected. Flush precedes unlink. */
    private fun collectImages(user: Int, stamp: Long) {
        if (stamp != epoch.get() || closing.get()) return
        val retained = submitAt(user, stamp) { history -> history.flush(); history.imageNames() }.get()
        images(user).collect(retained)
    }


    fun settings(user: Int) = configs[user] ?: GlobalClipboardSettings()
    fun capturing() = !closing.get() && !transitioning && settings(selectedUser).autoCapture
    fun snapshot(user: Int): GlobalClipboardSnapshot? {
        failures[user]?.let { throw CapabilityUnavailable("剪贴板历史不可用：${it.message}") }
        return snapshots[user]?.snapshot()
    }
    fun start(user: Int) {
        synchronized(lifecycle) {
            if (transitioning && !closing.get() && !switchQueued && user == selectedUser) {
                enqueueSwitch()
                return
            }
        }
        submit(user) { Unit }.whenComplete { _, failure ->
            if (failure != null) report(failure) else {
                captureChanged()
                val stamp = epoch.get()
                mediaWork { collectImages(user, stamp) }.whenComplete { _, error -> if (error != null) report(error) }
            }
        }
    }

    private fun history(user: Int, stamp: Long = epoch.get()): GlobalClipboardHistory {
        require(user in 0..21474)
        return histories.getOrPut(user) {
            val store = ClipboardSqliteStore(File(directory(user), "clipboard"))
            val history = try { GlobalClipboardHistory(store) } catch (failure: Throwable) { store.close(); throw failure }
            synchronized(lifecycle) {
                if (!closing.get() && stamp == epoch.get() && user == selectedUser) {
                    snapshots[user] = history.index
                    configs[user] = history.settings
                    failures.remove(user)
                }
            }
            history
        }
    }

    fun <T> submit(user: Int, action: (GlobalClipboardHistory) -> T): CompletableFuture<T> =
        submitAt(user, epoch.get(), action)

    private fun <T> submitAt(user: Int, stamp: Long, action: (GlobalClipboardHistory) -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        synchronized(lifecycle) {
            if (closing.get() || transitioning || user != selectedUser || stamp != epoch.get() || !slots.tryAcquire()) {
                result.completeExceptionally(CapabilityUnavailable("剪贴板历史忙碌或正在切换 / 退出"))
                return result
            }
            try {
                writer.execute {
                    try {
                        if (!result.isCancelled) {
                            check(!closing.get() && !transitioning && stamp == epoch.get() && user == selectedUser) { "clipboard_stale_user" }
                            val history = history(user, stamp)
                            val oldSettings = history.settings
                            val before = history.generation
                            val imagesBefore = history.imageRevision
                            val value = action(history)
                            // A user switch may invalidate publication during disk I/O. Its barrier
                            // still drains this writer before closing the old user's resources.
                            if (stamp == epoch.get() && user == selectedUser && !closing.get()) {
                                configs[user] = history.settings
                                if (oldSettings != history.settings) captureChanged()
                                if (history.generation != before) {
                                    scheduleFlush(user, history)
                                    if (imagesBefore != history.imageRevision) {
                                        imageCleanupNeeded.set(true)
                                        scheduleImageCleanup()
                                    }
                                    runCatching { changed(user, history.generation) }.onFailure(report)
                                    listeners[user]?.forEach { callback -> runCatching { callback(history.generation) }.onFailure(report) }
                                }
                                result.complete(value)
                            } else result.completeExceptionally(CapabilityUnavailable("用户已切换"))
                        }
                    } catch (failure: Throwable) { result.completeExceptionally(failure) }
                    finally { slots.release() }
                }
            } catch (failure: RejectedExecutionException) { slots.release(); result.completeExceptionally(failure) }
        }
        return result
    }

    private fun scheduleFlush(user: Int, history: GlobalClipboardHistory) {
        if (user in flushes || !history.dirty) return
        flushes[user] = writer.schedule({
            flushes.remove(user)
            try { history.flush(); failures.remove(user) }
            catch (failure: Throwable) { failures[user] = failure; report(failure) }
        }, 50, TimeUnit.MILLISECONDS)
    }

    fun imagePath(user: Int, entry: GlobalClipboardEntry): String {
        require(entry.kind == GlobalClipboardEntryKind.IMAGE)
        return ClipboardHistoryImages(context, File(directory(user), "clipboard/blobs")).path(requireNotNull(entry.uri))
    }
    fun imagePaths(user: Int, entry: GlobalClipboardEntry): Map<String, String> = entry.images.associate { image ->
        image.name to images(user).path(image.name)
    }
    fun toClip(entry: GlobalClipboardEntry, imageUris: Map<String, android.net.Uri> = emptyMap()): android.content.ClipData {
        fun item(value: GlobalClipboardItem) = android.content.ClipData.Item(value.text, value.html,
            value.intent?.let { android.content.Intent.parseUri(it, android.content.Intent.URI_INTENT_SCHEME) }, value.uri?.let { imageUris[it] ?: android.net.Uri.parse(it) })
        val values = entry.items.ifEmpty { listOf(GlobalClipboardItem(entry.text, entry.htmlText, entry.uri)) }
        val clip = android.content.ClipData(android.content.ClipDescription(entry.label, entry.mimeTypes.ifEmpty { listOf("text/plain") }.toTypedArray()), item(values.first()))
        values.drop(1).forEach { clip.addItem(item(it)) }
        return clip
    }
    fun open(user: Int, id: String, kind: String): android.os.ParcelFileDescriptor = submit(user) { history ->
        val entry = history.get(id) ?: error("clipboard_entry_missing")
        if (kind != "entry") {
            val image = entry.images.firstOrNull() ?: error("clipboard_image_missing")
            ClipboardHistoryImages(context, File(directory(user), "clipboard/blobs")).open(image.name, kind == "thumbnail")
        } else {
            val file = File.createTempFile("hukori-clipboard-", ".json", File(directory(user), "clipboard"))
            try {
                file.writeText(Wire.json.encodeToString(entry))
                android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            } finally { file.delete() }
        }
    }.get(10, TimeUnit.SECONDS)
    fun request(user: Int, request: GlobalClipboardRequest): GlobalClipboardReply {
        if (transitioning && user == selectedUser) start(user) // Explicit caller-driven recovery after a failed switch.
        if (request.operation == "add" && request.image.isNotEmpty()) {
            val added = addImage(user, request.image, request.label, request.pinned, "MANUAL").get(10, TimeUnit.SECONDS)
            return request(user, GlobalClipboardRequest(operation = "stats")).copy(entries = listOf(added.entry.listing()), changedCount = 1)
        }
        val future = submit(user) { history ->
            if (request.expectedSettings != null && request.expectedSettings != history.settings)
                error("剪贴板设置已变化，请重新读取后修改")
            if (request.expectedGeneration >= 0 && request.expectedGeneration != history.generation) error("clipboard_stale_generation")
            var changedCount = 0
            var rows = emptyList<GlobalClipboardEntry>()
            var matched = 0
            var next: Int? = null
            when (request.operation) {
                "stats" -> Unit
                "list" -> {
                    val page = ArrayList<GlobalClipboardEntry>(request.limit)
                    history.search(GlobalClipboardMatcher(request.query), request.query.scope).forEach { row ->
                        if (matched >= request.offset && page.size < request.limit) page.add(row.listing())
                        matched++
                    }
                    rows = page
                    next = (request.offset + rows.size).takeIf { it < matched }
                }
                "get" -> rows = listOfNotNull(history.get(request.id))
                "add" -> {
                    require(request.image.isEmpty()) { "clipboard_image_import_required" }
                    val now = System.currentTimeMillis()
                    rows = listOf(history.add(GlobalClipboardEntry(seq = 0, kind = GlobalClipboardEntryKind.TEXT,
                        text = request.text, label = request.label, pinned = request.pinned, createdAt = now, origin = "MANUAL",
                        mimeTypes = listOf("text/plain"))).entry)
                    changedCount = 1
                }
                "edit" -> { rows = listOfNotNull(history.edit(request.id, request.text, System.currentTimeMillis(), label = request.label,
                    pinned = request.pinned.takeIf { request.updatePinned }, expectedRevision = request.expectedEntryRevision)); changedCount = rows.size }
                "pin" -> { rows = listOfNotNull(history.pin(request.id, request.pinned, System.currentTimeMillis())); changedCount = rows.size }
                "delete" -> changedCount = history.delete(request.ids.ifEmpty { listOf(request.id) }, !request.includePinned)
                "clear" -> changedCount = history.delete(history.rows().map { it.id }, !request.includePinned)
                "deduplicate" -> changedCount = history.deduplicate(request.keepPinnedFirst)
                "settings" -> request.settings?.let { history.configure(it) }
                else -> error("clipboard_operation_unavailable")
            }
            if (request.operation in setOf("delete", "clear", "settings", "deduplicate")) history.flush()
            GlobalClipboardReply(if (request.operation == "get") rows else rows.map { it.listing() }, history.settings, history.generation, history.size, history.pinnedCount,
                matchedCount = matched, changedCount = changedCount, nextOffset = next, droppedCaptures = droppedCaptures.get())
        }
        return try {
            future.get(10, TimeUnit.SECONDS)
        }
        catch (failure: ExecutionException) { throw failure.cause ?: failure }
        catch (failure: Throwable) { future.cancel(false); throw failure }
    }

    fun userChanged(previous: Int, next: Int) {
        synchronized(lifecycle) {
            check(!closing.get())
            epoch.incrementAndGet()
            selectedUser = next
            transitioning = true
            snapshots.clear(); configs.clear()
            synchronized(selfWrites) { selfWrites.clear(); applied.clear() }
            if (!switchQueued) enqueueSwitch()
        }
        listeners[previous]?.forEach { callback -> runCatching { callback(-1) }.onFailure(report) }
    }

    /** One coalesced switch event plus one close barrier fit the reserved media queue capacity. */
    private fun enqueueSwitch() {
        switchQueued = true
        media.execute {
            try { uriAccess?.close(); uriAccess = null }
            catch (failure: Throwable) {
                synchronized(lifecycle) { switchQueued = false }
                failures[selectedUser] = failure
                report(failure)
                return@execute
            }
            clearNames()
            val stamp = epoch.get()
            val next = selectedUser
            writer.execute {
                try {
                    flushes.values.forEach { it.cancel(false) }; flushes.clear()
                    var cleanupFailure: Throwable? = null
                    histories.entries.toList().forEach { (user, history) ->
                        try {
                            history.close(); histories.remove(user); snapshots.remove(user); configs.remove(user); failures.remove(user)
                        } catch (failure: Throwable) {
                            if (cleanupFailure == null) cleanupFailure = failure else cleanupFailure!!.addSuppressed(failure)
                        }
                    }
                    cleanupFailure?.let { throw it }
                    if (!closing.get() && stamp == epoch.get()) history(next, stamp)
                    synchronized(lifecycle) {
                        switchQueued = false
                        if (!closing.get()) {
                            if (stamp == epoch.get()) transitioning = false
                            else enqueueSwitch()
                        }
                    }
                    if (!closing.get() && !transitioning) captureChanged()
                } catch (failure: Throwable) {
                    synchronized(lifecycle) {
                        switchQueued = false
                        if (!closing.get() && stamp != epoch.get()) enqueueSwitch()
                    }
                    failures[next] = failure
                    report(failure)
                }
            }
        }
    }

    fun isIdle() = !transitioning && slots.availablePermits() == 128 && writer.activeCount == 0 && writer.queue.isEmpty() &&
        mediaSlots.availablePermits() == 128 && media.activeCount == 0 && media.queue.isEmpty()

    override fun close() {
        synchronized(lifecycle) {
            val previous = closeAttempt
            if (previous != null && (!previous.isDone || !previous.isCompletedExceptionally)) return
            closing.set(true)
            epoch.incrementAndGet()
            val attempt = CompletableFuture<Unit>()
            closeAttempt = attempt
            media.execute {
                try { uriAccess?.close(); uriAccess = null } catch (failure: Throwable) { report(failure) }
                services.toList().forEach { service ->
                    try { service.close(); services.remove(service) } catch (error: Throwable) { report(error) }
                }
                clearNames()
                synchronized(selfWrites) { selfWrites.clear(); applied.clear() }
                listeners.clear()
                writer.execute {
                    var failure: Throwable? = null
                    flushes.values.forEach { it.cancel(false) }
                    flushes.clear()
                    histories.entries.toList().forEach { (user, history) ->
                        try { history.close(); histories.remove(user); snapshots.remove(user); configs.remove(user) }
                        catch (error: Throwable) {
                            if (failure == null) failure = error else failure!!.addSuppressed(error)
                        }
                    }
                    if ((services.isNotEmpty() || uriAccess != null) && failure == null) failure = IllegalStateException("clipboard_services_busy")
                    if (failure != null) attempt.completeExceptionally(failure!!)
                    else {
                        media.shutdown()
                        writer.shutdown()
                        attempt.complete(Unit)
                    }
                }
            }
        }
    }

    fun awaitClosed(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun remaining() = maxOf(0L, deadline - System.nanoTime())
        return try {
            val attempt = closeAttempt ?: return false
            attempt.get(remaining(), TimeUnit.NANOSECONDS)
            writer.awaitTermination(remaining(), TimeUnit.NANOSECONDS) && media.awaitTermination(remaining(), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) { false }
    }
}
