package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.withLock

/** The platform owns handles; consumers only receive immutable, serializable values. */
interface ScreenContentPort : AutoCloseable {
    fun setInterests(queries: List<ScreenQuery>, changed: (ScreenChange) -> Unit)
    fun capture(query: ScreenQuery, token: RunToken): ScreenSnapshot
    fun captureChanged(query: ScreenQuery, token: RunToken, change: ScreenChange): ScreenSnapshot = capture(query,token)
    fun isInteractive(): Boolean = true
    fun diagnostics(): Map<String,Long> = emptyMap()
}
data class ScreenChange(val displayId: Int, val windowId: Int = -1, val sourceId: String? = null,
    val capturedNanos: Long = System.nanoTime(), val eventText: List<String> = emptyList(), val packageName: String = "",
    val eventType: Int = 0, val resynchronize: Boolean = false, val synchronizeNow: Boolean = false)
interface ScreenTaskQueue : AutoCloseable {
    fun post(delayMs: Long = 0, task: () -> Unit): AutoCloseable
}
class ScreenWorker : ScreenTaskQueue {
    private val executor = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "hukori-screen-content").apply { isDaemon = true } }.apply {
        removeOnCancelPolicy = true; setKeepAliveTime(10, TimeUnit.SECONDS); allowCoreThreadTimeOut(true)
    }
    override fun post(delayMs: Long, task: () -> Unit): AutoCloseable {
        val future = executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        return AutoCloseable { future.cancel(false) }
    }
    override fun close() { executor.shutdownNow() }
}

/** Shared, event-driven snapshots. No timers are scheduled without an event or initial subscription. */
class ScreenContentEngine(private val port: ScreenContentPort, private val tasks: ScreenTaskQueue = ScreenWorker(),
    private val now: () -> Long = System::nanoTime) : AutoCloseable {
    data class Hit(val key: String, val occurrence: ScreenOccurrence, val match: ScreenMatch, val previous: List<ScreenNode>)
    private class Watch(val key: String, val spec: ScreenWatchSpec, var callback: ((Hit) -> Unit)?, var onClosed: (() -> Unit)?,
        var snapshotCallback: ((ScreenSnapshot) -> Unit)? = null,
        var changeCallback: ((ScreenChange) -> Unit)? = null) {
        var ready=false
        val selector = ScreenSelector(spec.query)
        val state = ScreenMatchState(spec.query.maxNodes)
    }
    private data class Lane(val displayId: Int, val timely: Boolean)
    private class Batch(var change: ScreenChange, val firstNanos: Long, val epoch: Long) {
        val texts = ArrayList<ScreenChange>()
        var textBytes = 0L
    }
    private data class Pending(val batch: Batch, val ticket: Long, val handle: AutoCloseable)
    private val lock = Any()
    private val interestLock = java.util.concurrent.locks.ReentrantLock(true)
    private val readLock = java.util.concurrent.locks.ReentrantLock(true)
    private val watches = LinkedHashMap<String, Watch>()
    private val pending = HashMap<Lane, Pending>()
    private val immediate = HashMap<Int, ScreenQuery>()
    private val activeSamples = HashMap<RunToken, Int>()
    private var leaseSequence = 0
    private var pendingSequence = 0L
    private var revision = 0L
    private var queuedTexts = 0
    private var queuedTextBytes = 0L
    private var processing = 0
    private var closed = false
    val captures = AtomicLong(); val failures = AtomicLong(); val overflows = AtomicLong(); val events = AtomicLong()
    private val coalesced = AtomicLong(); private val incomplete = AtomicLong(); private val observed = AtomicLong()
    private val unknown = AtomicLong(); private val unchanged = AtomicLong(); private val delivered = AtomicLong()
    private val filteredAppeared = AtomicLong(); private val filteredChanged = AtomicLong(); private val filteredDisappeared = AtomicLong()
    private val maxQueueDelay = AtomicLong(); private val maxCaptureDuration = AtomicLong()
    @Volatile var lastIssue: String? = null; private set

    private fun updateInterests(token:RunToken=RunToken()) = token.withExecutionLock(interestLock) {
        val queries=synchronized(lock) {
            if(closed)return@withExecutionLock
            (watches.values.map { ScreenContent.captureScope(it.spec.query).copy(eventMode=it.spec.mode) } + immediate.values.map(ScreenContent::captureScope)).distinct()
        }
        port.setInterests(queries,::changed)
    }
    /** Reconcile all current owners after an explicit subscription update or removal failed. */
    fun reapplyInterests() = updateInterests()

    fun subscribe(key: String, spec: ScreenWatchSpec, callback: (Hit) -> Unit): AutoCloseable = subscribe(key, spec, null, callback)
    internal fun subscribe(key: String, spec: ScreenWatchSpec, onClosed: (() -> Unit)?, callback: (Hit) -> Unit): AutoCloseable {
        return subscribe(Watch(key, spec, callback, onClosed))
    }
    /** Action waits need focus and geometry updates, including empty snapshots. Text triggers keep their own match state. */
    fun observe(key: String, query: ScreenQuery, callback: (ScreenSnapshot) -> Unit): AutoCloseable =
        subscribe(Watch(key, ScreenWatchSpec(query, ScreenCaptureMode.EVERY_CHANGE), null, null, callback))

    /** Source notifications without a node traversal or synthesized initial event.
     * Consumers only invalidate owned work; they must not block this delivery thread. */
    fun observeChanges(key: String, query: ScreenQuery, callback: (ScreenChange) -> Unit): AutoCloseable =
        subscribe(Watch(key, ScreenWatchSpec(query, ScreenCaptureMode.EVERY_CHANGE), null, null, changeCallback = callback))

    private fun subscribe(watch: Watch): AutoCloseable {
        val key = watch.key
        val spec = watch.spec
        synchronized(lock) {
            check(!closed); require(key !in watches)
            watches[key] = watch
        }
        try {
            updateInterests()
            synchronized(lock) { check(!closed && watches[key]===watch);watch.ready=true }
        } catch(t:Throwable) {
            synchronized(lock) { if(watches[key]===watch)watches.remove(key) }
            runCatching { updateInterests() }.onFailure(t::addSuppressed);throw t
        }
        val releaseLock = java.util.concurrent.locks.ReentrantLock()
        var released = false
        val lease = AutoCloseable { releaseLock.withLock {
            if (released) return@withLock
            synchronized(lock) {
                if(watches[key] === watch) {
                    watches.remove(key); watch.state.reset(); watch.callback = null; watch.onClosed = null
                    watch.snapshotCallback = null; watch.changeCallback = null
                    activeSamples.filterValues { display -> watches.values.none { it.spec.query.displayId == display && it.changeCallback == null } }.keys.forEach { it.cancelled = true }
                    pending.keys.filter { lane -> rowsLocked(lane, pending.getValue(lane).batch.change).isEmpty() }.forEach(::cancelLocked)
                }
            }
            // If the source cannot unregister, an explicit close retries reconciliation.
            updateInterests(); released = true
        } }
        try { if (watch.changeCallback == null) changed(ScreenChange(spec.query.displayId, resynchronize = true, synchronizeNow = true), false) }
        catch(error: Throwable) { try { lease.close() } catch(cleanup: Throwable) { error.addSuppressed(cleanup) }; throw error }
        return lease
    }
    /** Holds platform/window connections until the owning action actually exits. */
    fun acquire(query: ScreenQuery, token: RunToken): AutoCloseable {
        token.check()
        val id=synchronized(lock){check(!closed);(++leaseSequence).also{immediate[it]=query}}
        try { updateInterests(token) } catch(t:Throwable) {
            synchronized(lock){immediate.remove(id)}
            runCatching{updateInterests()}.onFailure{t.addSuppressed(it)};throw t
        }
        return object : AutoCloseable {
            private var released = false
            override fun close() = interestLock.withLock {
                if (!released) {
                    synchronized(lock) { immediate.remove(id) }
                    // A failed source update still owns its platform handles. Keep
                    // this lease retryable until the source confirms the removal.
                    updateInterests()
                    released = true
                }
            }
        }
    }
    fun read(query: ScreenQuery, token: RunToken): ScreenSnapshot {
        token.check()
        val lease = synchronized(lock) { check(!closed);(++leaseSequence).also { immediate[it]=query } }
        try {
            updateInterests(token)
            return capture(query, token)
        } finally { synchronized(lock) { immediate.remove(lease) };updateInterests() }
    }
    private fun capture(query: ScreenQuery, token: RunToken) = token.withExecutionLock(readLock) {
        token.check(); synchronized(lock) { check(!closed) }
        captures.incrementAndGet()
        // The source owns consistency recovery and its original monotonic deadline.
        port.capture(query, token).withReadScope(query).also { token.check() }
    }
    private data class ReadInterest(val engine: ScreenContentEngine, val query: ScreenQuery)
    internal fun readInExecution(query: ScreenQuery, token: RunToken): ScreenSnapshot {
        if(token.executionScope < 0) return read(query, token)
        val scope = ScreenContent.captureScope(query).copy(characterBounds = false, maxNodes = 10000, timeoutMs = 3000)
        token.executionResources.retain(ReadInterest(this, scope), token) { acquire(scope, token) }
        return capture(query, token)
    }
    fun changed(change: ScreenChange) = changed(change, true)
    private fun changed(change: ScreenChange, sourceEvent: Boolean) {
        val signals = synchronized(lock) {
            if(closed) return
            val interested = watches.values.filter { it.ready && it.spec.query.displayId == change.displayId &&
                (change.resynchronize || change.packageName.isEmpty() || it.spec.query.packages.isEmpty() || change.packageName in it.spec.query.packages) }
            val selected = interested.filter { it.changeCallback == null }
            if(!port.isInteractive()) reset()
            else if(selected.isNotEmpty()) {
                events.incrementAndGet()
                if(change.synchronizeNow) cancelLocked(Lane(change.displayId, false))
                if(change.synchronizeNow || selected.any { it.spec.mode == ScreenCaptureMode.EVERY_CHANGE }) enqueueLocked(Lane(change.displayId, true), change)
                if(!change.synchronizeNow && selected.any { it.spec.mode == ScreenCaptureMode.POWER_SAVE }) enqueueLocked(Lane(change.displayId, false), change)
            }
            if (sourceEvent) interested.filter { it.changeCallback != null } else emptyList()
        }
        for (watch in signals) {
            val callback = synchronized(lock) { watch.changeCallback.takeIf { !closed && watches[watch.key] === watch } } ?: continue
            try { callback(change) } catch (error: Exception) { failures.incrementAndGet(); lastIssue = error.message }
        }
    }
    private fun cancelLocked(lane: Lane) {
        pending.remove(lane)?.let { it.handle.close(); queuedTexts -= it.batch.texts.size; queuedTextBytes -= it.batch.textBytes }
    }
    private fun enqueueLocked(lane: Lane, change: ScreenChange) {
        val old = pending[lane]
        val batch = if(old != null) {
            coalesced.incrementAndGet()
            old.batch.apply { this.change = change.copy(eventText = emptyList(),
                resynchronize = change.resynchronize || this.change.resynchronize || change.windowId != this.change.windowId,
                synchronizeNow = change.synchronizeNow || this.change.synchronizeNow) }
        } else Batch(change.copy(eventText = emptyList()), now(), revision)
        if(lane.timely && change.eventType == 16 && change.eventText.isNotEmpty()) {
            val bytes = 256L + change.eventText.sumOf { 2L * it.length + 32L }
            if(queuedTexts < 256 && queuedTextBytes + bytes <= 1024 * 1024) {
                batch.texts += change.copy(eventText = change.eventText.toList()); queuedTexts++
                batch.textBytes += bytes; queuedTextBytes += bytes
            }
            else { overflows.incrementAndGet(); lastIssue = "screen_text_event_queue_overflow"; batch.change = batch.change.copy(resynchronize = true) }
        }
        if(old != null && old.batch === batch && lane.timely) return // One pending read of current state.
        old?.handle?.close()
        val delay = if(lane.timely) 0L else minOf(150L, (250L - TimeUnit.NANOSECONDS.toMillis(now() - batch.firstNanos)).coerceAtLeast(0))
        scheduleLocked(lane, batch, delay)
    }
    private fun scheduleLocked(lane: Lane, batch: Batch, delayMs: Long) {
        val ticket = ++pendingSequence
        val handle = tasks.post(delayMs) {
            val accepted = synchronized(lock) {
                if(pending[lane]?.ticket != ticket) false else {
                    pending.remove(lane); queuedTexts -= batch.texts.size; queuedTextBytes -= batch.textBytes; processing++; true
                }
            }
            if(!accepted) return@post
            maxQueueDelay.accumulateAndGet((now() - batch.firstNanos).coerceAtLeast(0), ::maxOf)
            try { sample(lane, batch) }
            finally { synchronized(lock) { processing-- } }
        }
        pending[lane] = Pending(batch, ticket, handle)
    }
    private fun rowsLocked(lane: Lane, change: ScreenChange) = watches.values.filter {
        it.ready && it.changeCallback == null &&
        it.spec.query.displayId == lane.displayId && (change.synchronizeNow || (it.spec.mode == ScreenCaptureMode.EVERY_CHANGE) == lane.timely)
    }
    private fun sample(lane: Lane, batch: Batch) {
        val change = batch.change
        val rows = synchronized(lock) {
            if(closed || revision != batch.epoch || !port.isInteractive()) return
            rowsLocked(lane, change)
        }
        if(rows.isEmpty()) return
        val queries = rows.map { it.spec.query }
        val combined = queries.distinct().singleOrNull() ?: ScreenQuery(displayId = lane.displayId,
            packages = if(queries.any { it.packages.isEmpty() }) emptySet() else queries.flatMap { it.packages }.toSet(),
            windowTypes = if(queries.any { it.windowTypes.isEmpty() }) emptySet() else queries.flatMap { it.windowTypes }.toSet(),
            characterBounds = queries.any { it.characterBounds }, enhancedPackages = queries.flatMap { it.enhancedPackages }.toSet(),
            toolTextMetadata = queries.any { it.toolTextMetadata },
            maxNodes = queries.maxOf { it.maxNodes }, timeoutMs = queries.minOf { it.timeoutMs })
        val token = RunToken().apply { deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(combined.timeoutMs) }
        synchronized(lock) { if(closed || revision != batch.epoch) return; activeSamples[token] = lane.displayId }
        val snapshot = try { token.withExecutionLock(readLock) {
            token.check(); captures.incrementAndGet()
            val start = now()
            try { port.captureChanged(combined, token, change) }
            finally { maxCaptureDuration.accumulateAndGet((now() - start).coerceAtLeast(0), ::maxOf) }
        } }
        catch(e: CancellationException) { return }
        catch(e: Exception) { failures.incrementAndGet(); lastIssue = e.message ?: e.javaClass.simpleName; return }
        finally { synchronized(lock) { activeSamples.remove(token) } }
        if(!snapshot.completeFor(combined)) { incomplete.incrementAndGet(); lastIssue = snapshot.issues.joinToString { it.code } }
        val hits = ArrayList<Pair<Watch, Hit>>()
        val snapshots = ArrayList<Pair<Watch, ScreenSnapshot>>()
        synchronized(lock) {
            if(closed || revision != batch.epoch || !port.isInteractive()) return
            for(row in rows) {
                if(watches[row.key] !== row) continue
                fun apply(result: ScreenMatch) {
                    val before = row.state.previous
                    val occurrence = row.state.apply(result, result.snapshot.completeFor(row.spec.query))
                    if(!result.known) { unknown.incrementAndGet(); return }
                    if(occurrence == null) { unchanged.incrementAndGet(); return }
                    if(row.spec.occurrence.accepts(occurrence)) hits += row to Hit(row.key, occurrence, result, before)
                    else when(occurrence) {
                        ScreenOccurrence.APPEARED -> filteredAppeared.incrementAndGet()
                        ScreenOccurrence.CHANGED -> filteredChanged.incrementAndGet()
                        ScreenOccurrence.DISAPPEARED -> filteredDisappeared.incrementAndGet()
                        ScreenOccurrence.APPEARED_OR_CHANGED -> error("Not an observed occurrence")
                    }
                }
                val scoped = snapshot.withReadScope(row.spec.query)
                if(row.snapshotCallback != null) { snapshots += row to scoped; continue }
                val match = row.selector.match(scoped)
                // Event text has no traversal position. Scoped watches use the sampled nodes,
                // otherwise an out-of-range transient value could trigger a false positive.
                if(row.spec.mode == ScreenCaptureMode.EVERY_CHANGE && row.spec.query.readScope.mode == ScreenReadMode.ALL) for((eventIndex, event) in batch.texts.withIndex()) {
                    val window = snapshot.windows.firstOrNull { it.id == event.windowId } ?: continue
                    val eventNodes = event.eventText.mapIndexed { index, text -> ScreenNode(
                        id = event.sourceId?.let { if(index == 0) it else "$it:event:$index" } ?: "event:${event.capturedNanos}:$index",
                        windowId = window.id, windowGeneration = window.generation, packageName = event.packageName, text = text, source = "EVENT_TEXT") }
                    val eventSnapshot = snapshot.copy(capturedNanos = event.capturedNanos, nodes = eventNodes, complete = false,
                        issues = listOf(ScreenIssue("EVENT_TEXT_ONLY", "事件发生时的文字；坐标和完整节点不可恢复", window.id)), source = "EVENT_TEXT")
                    val eventMatch = row.selector.match(eventSnapshot)
                    // The last value can be represented by the richer current nodes. Do not turn
                    // absent geometry/descriptions in an event payload into a second content change.
                    val sameAsCurrent = eventIndex == batch.texts.lastIndex && match.matched &&
                        eventMatch.nodes.map { it.text } == match.nodes.map { it.text }
                    if(eventMatch.matched && !sameAsCurrent) apply(eventMatch)
                }
                apply(match)
            }
        }
        for((row, value) in snapshots) {
            if(synchronized(lock) { closed || revision != batch.epoch || watches[row.key] !== row }) continue
            val callback = row.snapshotCallback ?: continue
            try { callback(value); observed.incrementAndGet() } catch(e: Exception) { failures.incrementAndGet(); lastIssue = e.message }
        }
        for((row, hit) in hits) {
            if(synchronized(lock) { closed || revision != batch.epoch || watches[row.key] !== row }) continue
            val callback = row.callback ?: continue
            try { callback(hit); delivered.incrementAndGet() } catch(e: Exception) { failures.incrementAndGet(); lastIssue = e.message }
        }
    }
    fun reset() { synchronized(lock) {
        revision++; activeSamples.keys.forEach { it.cancelled = true }
        pending.values.forEach { it.handle.close() }; pending.clear(); queuedTexts = 0; queuedTextBytes = 0
        watches.values.forEach { it.state.reset() }
    } }
    fun counters(): Map<String, Long> = mapOf(
        "events" to events.get(), "captures" to captures.get(), "failures" to failures.get(), "queueOverflows" to overflows.get(),
        "coalescedEvents" to coalesced.get(), "incompleteCaptures" to incomplete.get(),
        "observedSnapshots" to observed.get(), "unknownMatches" to unknown.get(), "unchangedMatches" to unchanged.get(), "deliveredHits" to delivered.get(),
        "filteredAppeared" to filteredAppeared.get(), "filteredChanged" to filteredChanged.get(), "filteredDisappeared" to filteredDisappeared.get(),
        "maxQueueDelayNanos" to maxQueueDelay.get(), "maxCaptureDurationNanos" to maxCaptureDuration.get()
    ) + synchronized(lock) { mapOf("pendingReads" to pending.size.toLong(), "pendingTextEvents" to queuedTexts.toLong(), "pendingTextBytes" to queuedTextBytes, "processingSamples" to processing.toLong(), "activeReads" to activeSamples.size.toLong()) } + port.diagnostics()
    fun diagnostics(): Map<String, Any?> = counters() + ("lastIssue" to lastIssue)
    fun isIdle() = !interestLock.isLocked && synchronized(lock) { immediate.isEmpty() && processing == 0 && activeSamples.isEmpty() && pending.isEmpty() }
    override fun close() {
        val notify = synchronized(lock) {
            if(closed) return
            closed = true; revision++
            val callbacks = watches.values.mapNotNull { it.onClosed }
            watches.values.forEach { it.state.reset(); it.callback = null; it.onClosed = null; it.snapshotCallback = null; it.changeCallback = null }; watches.clear(); immediate.clear()
            activeSamples.keys.forEach { it.cancelled = true }
            pending.values.forEach { it.handle.close() }; pending.clear(); queuedTexts = 0; queuedTextBytes = 0
            callbacks
        }
        notify.forEach { runCatching(it).onFailure { failures.incrementAndGet(); lastIssue = it.message } }
        try { tasks.close() } finally { interestLock.withLock { readLock.withLock { port.close() } } }
    }
}

object ScreenContentRuntime {
    private fun incompleteDetails(snapshot: ScreenSnapshot): String {
        if(snapshot.issues.isEmpty()) return "未提供具体原因"
        val details = snapshot.issues.take(4).joinToString("；") { issue ->
            val window = issue.windowId?.let { "[窗口 $it]" }.orEmpty()
            "${issue.code.take(48)}$window ${issue.message.replace('\n', ' ').replace('\r', ' ').take(96)}"
        }
        return details + if(snapshot.issues.size > 4) "；另有 ${snapshot.issues.size - 4} 项（JSON 可查看全部）" else ""
    }
    fun register(handlers: CapabilityHandlers, engine: ScreenContentEngine, guard: (RunToken) -> Unit) {
        ScreenContent.nodes.forEach { id -> handlers.registerPrepared(id, { node ->
            ScreenContent.validate(node)
            val values = node.configuration + node.boundParameters
            val base = ScreenContent.query(values)
            val output = ScreenContent.text(values, "output", "JSON")
            val query = base.copy(decisionOnly = id == ScreenContent.MATCH, projection = when {
                id == ScreenContent.MATCH -> ScreenProjection.MATCH
                output == "TEXT" -> ScreenProjection.TEXT
                else -> ScreenProjection.FULL
            })
            val selector = ScreenSelector(query)
            val nativeSelector = ScreenSelector(base)
            val fullScope = ScreenContent.captureScope(base)
            val scope = if(base.readScope.mode == ScreenReadMode.ALL) fullScope else base
            PreparedScript { _, token ->
                token.check(); guard(token)
                // Full native conditions share an instant. Bounded acquisitions have exact
                // keys and must agree on the source generation before joining that instant.
                val snapshot = if(token.nativeCondition) {
                    val cached = token.nativeSamples[fullScope] as? ScreenSnapshot
                        ?: token.nativeSamples[scope] as? ScreenSnapshot
                    (cached ?: engine.readInExecution(scope, token).also { sampled ->
                        if(token.nativeSamples.entries.any { (key, value) -> key is ScreenQuery &&
                                key.displayId == scope.displayId && value is ScreenSnapshot &&
                                (value.userId != sampled.userId || value.generation != sampled.generation) })
                            throw CapabilityUnavailable("同组屏幕条件采样期间内容已变化，不能混用不同时间的节点")
                        token.nativeSamples[scope] = sampled
                    }).withReadScope(base)
                } else engine.readInExecution(query, token)
                val activeSelector = if(token.nativeCondition) nativeSelector else selector
                val activeQuery = if(token.nativeCondition) base else query
                if(id == ScreenContent.MATCH) {
                    val match = activeSelector.match(snapshot)
                    if(!match.known) throw CapabilityUnavailable("屏幕内容读取不完整，不能判断不存在：${snapshot.issues.joinToString { it.message }}")
                    match.matched
                } else {
                    val selected = activeSelector.select(snapshot)
                    when(output) {
                        "TEXT" -> { if(!snapshot.completeFor(activeQuery)) throw CapabilityUnavailable("屏幕文本读取不完整：${incompleteDetails(snapshot)}"); selected.text }
                        "OBJECT" -> CapabilityRules.plain(selected.json())
                        else -> selected.json().toString()
                    }
                }
            }
        }, ConditionHandler { it as? Boolean ?: error("屏幕条件需要 Boolean") }) }
    }
}

/** Invocation-owned script surface. Waits subscribe to changes; they never rescan on a timer. */
class ScreenApi(private val engine: ScreenContentEngine, private val token: RunToken, private val guard: () -> Unit) {
    private fun query(json: String) = ScreenContent.query(Wire.json.parseToJsonElement(json).jsonObject)
    private fun read(query: ScreenQuery): ScreenSnapshot { guard(); token.check(); return engine.readInExecution(query, token) }
    private fun read(json: String): ScreenSnapshot = read(query(json))
    @JvmOverloads fun capture(options: String = "{}"): Any = CapabilityRules.plain(ScreenSelector(query(options)).select(read(options)).json())!!
    @JvmOverloads fun json(options: String = "{}"): String = ScreenSelector(query(options)).select(read(options)).json().toString()
    @JvmOverloads fun text(options: String = "{}"): String { val query = query(options).copy(projection = ScreenProjection.TEXT); val snapshot = read(query); check(snapshot.completeFor(query)) { "屏幕内容不完整" }; return ScreenSelector(query).select(snapshot).text }
    @JvmOverloads fun windows(options: String = "{}"): Any = CapabilityRules.plain(read(options).json().getValue("windows"))!!
    @JvmOverloads fun nodes(options: String = "{}"): Any = CapabilityRules.plain(ScreenSelector(query(options)).select(read(options)).json().getValue("nodes"))!!
    @JvmOverloads fun exists(options: String = "{}"): Boolean { val query = query(options).copy(decisionOnly = true, projection = ScreenProjection.MATCH); val m = ScreenSelector(query).match(read(query)); check(m.known) { "屏幕内容不完整" }; return m.matched }
    @JvmOverloads fun count(options: String = "{}"): Int { val query = query(options).copy(projection = ScreenProjection.MATCH); val m = ScreenSelector(query).match(read(query)); check(m.snapshot.completeFor(query)) { "屏幕内容不完整" }; return m.nodes.size }
    @JvmOverloads fun at(x: Int, y: Int, options: String = "{}"): Any {
        val snapshot = read(options)
        val hit = ScreenSelector(query(options)).select(snapshot).nodes.filter { it.boundsInScreen?.let { b -> x >= b.left && x < b.right && y >= b.top && y < b.bottom } == true }
        return CapabilityRules.plain(snapshot.copy(nodes = hit).json().getValue("nodes"))!!
    }
    fun difference(before: String, after: String): Any {
        guard(); token.check()
        val a = Wire.json.decodeFromString<ScreenSnapshot>(before).nodes.associateBy { it.key }
        val b = Wire.json.decodeFromString<ScreenSnapshot>(after).nodes.associateBy { it.key }
        return mapOf("added" to (b.keys-a.keys).toList(), "removed" to (a.keys-b.keys).toList(), "changed" to b.keys.filter { it in a && a[it] != b[it] })
    }
    @JvmOverloads fun first(options: String = "{}"): Any? {
        val query = query(options).copy(decisionOnly = true)
        val snapshot = ScreenSelector(query).select(read(query))
        return (CapabilityRules.plain(snapshot.json().getValue("nodes")) as List<*>).firstOrNull()
    }
    @JvmOverloads fun bounds(options: String = "{}"): Any = (nodes(options) as List<*>).map { (it as Map<*,*>)["boundsInScreen"] }
    @JvmOverloads fun children(id: String, windowId: Int, options: String = "{}"): Any {
        val snapshot=read(options); val values=snapshot.nodes.filter {it.windowId==windowId && it.parentId==id}
        return CapabilityRules.plain(snapshot.copy(nodes=values).json().getValue("nodes"))!!
    }
    @JvmOverloads fun parents(id: String, windowId: Int, options: String = "{}"): Any {
        val snapshot=read(options); val index=snapshot.nodes.filter {it.windowId==windowId}.associateBy {it.id}
        val result=ArrayList<ScreenNode>();val seen=HashSet<String>();var parent=index[id]?.parentId
        while(parent!=null && seen.add(parent)) {val node=index[parent] ?: break;result+=node;parent=node.parentId}
        return CapabilityRules.plain(snapshot.copy(nodes=result).json().getValue("nodes"))!!
    }
    fun diagnostics(): Any {guard();token.check();return engine.diagnostics()}
    fun capabilities(): Any {guard();token.check();return mapOf("ocr" to false,"coordinateSpace" to "DISPLAY_PIXELS","schemaVersion" to 1,
        "eventDriven" to true,"modes" to ScreenCaptureMode.entries.map {it.name},"readModes" to ScreenReadMode.entries.map {it.name},
        "nodeOrder" to "Window order, then breadth-first child order; ranges start at 1", "complete" to "Check snapshot.complete, coverage.queryComplete and issues")}
    @JvmOverloads fun waitFor(options: String, timeoutMs: Long = 10000): Any? {
        guard(); token.check(); require(timeoutMs in 1..300000)
        val result = CompletableFuture<ScreenContentEngine.Hit>()
        token.onCancellation { result.completeExceptionally(CancellationException("执行已取消")) }.use {
            token.check()
            engine.subscribe("script:${java.util.UUID.randomUUID()}", ScreenWatchSpec(query(options), ScreenCaptureMode.EVERY_CHANGE),
                onClosed = { result.completeExceptionally(CancellationException("屏幕内容服务已关闭")) }) { result.complete(it) }.use {
                guard(); token.check()
                val remaining = minOf(TimeUnit.MILLISECONDS.toNanos(timeoutMs), token.deadlineNanos - System.nanoTime()).coerceAtLeast(1)
                try {
                    val hit = result.get(remaining, TimeUnit.NANOSECONDS)
                    guard(); token.check()
                    return CapabilityRules.plain(hit.match.snapshot.json())
                } catch(_: TimeoutException) {
                    guard(); token.check(); return null
                } catch(error: ExecutionException) {
                    throw error.cause ?: error
                } catch(_: InterruptedException) {
                    Thread.currentThread().interrupt(); throw CancellationException("执行已取消")
                }
            }
        }
    }
}
