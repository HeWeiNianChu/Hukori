package com.hewei.hukori.data

import android.content.Context
import android.os.IBinder
import android.util.AtomicFile
import com.hewei.hukori.ipc.IHukoriExecutionListener
import com.hewei.hukori.ipc.IHukoriRuntime
import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** One owner for card, editor and shortcut execution state; observers never own the actual job. */
data class ExecutionUiState(
    val executionId: String? = null,
    val submitting: Boolean = false,
    val cancelling: Boolean = false,
    val unknown: Boolean = false,
)

class ExecutionMonitor(context: Context, private val repo: Repository) {
    private val appContext = context.applicationContext ?: context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val lock = Mutex()
    private val observers = AtomicInteger()
    private var observerJob: Job? = null
    private var remote: IHukoriRuntime? = null
    private var binder: IBinder? = null
    private var protocol = 1
    private val history = ConcurrentHashMap<String, ExecutionRecord>()
    private val historyFile by lazy { AtomicFile(File(appContext.cacheDir, "execution-history-cache.json")) }
    private var lastPersisted = ""
    private var readableHistory = true
    val records = MutableStateFlow<List<ExecutionRecord>>(emptyList())
    val running = MutableStateFlow<Map<String, ExecutionUiState>>(emptyMap())
    val state = MutableStateFlow(RuntimeState())
    val notice = MutableStateFlow("")
    val submissions = MutableStateFlow<Map<String, ExecutionSubmission>>(emptyMap())
    private val bootCount by lazy { android.provider.Settings.Global.getInt(appContext.contentResolver, "boot_count", -1) }
    private val submissionFile by lazy { AtomicFile(File(appContext.cacheDir, "execution-submissions.json")) }
    private val submissionDiskLock = Any()
    private val detailCache = SharedResultCache<String, ExecutionDetail>(scope, 8L * 1024 * 1024) { detail ->
        detail.sections.sumOf { (it.text.length + it.label.length + it.nodeId.length).toLong() * 2 + 128 }
    }
    private val diskWrites = Channel<Unit>(Channel.CONFLATED)
    private var historyReadAt = 0L
    private val detailDirectory by lazy { File(appContext.cacheDir, "execution-details").apply { mkdirs() } }
    private fun writeSubmissions() = synchronized(submissionDiskLock) {
        runCatching {
            val bytes = Wire.json.encodeToString(submissions.value.values.toList()).toByteArray()
            val stream = submissionFile.startWrite()
            try { stream.write(bytes); submissionFile.finishWrite(stream) }
            catch (error: Throwable) { submissionFile.failWrite(stream); throw error }
        }
        Unit
    }
    private val listener = object : IHukoriExecutionListener.Stub() {
        override fun onExecutionsChanged() { wake.trySend(Unit) }
    }
    private fun persistSoon() { diskWrites.trySend(Unit) }
    private fun writeHistory() {
        if (!readableHistory) return
        val encoded = Wire.json.encodeToString(records.value)
        if (encoded == lastPersisted) return
        val stream = historyFile.startWrite()
        try { stream.write(encoded.toByteArray()); historyFile.finishWrite(stream); lastPersisted = encoded }
        catch (error: Throwable) { historyFile.failWrite(stream); throw error }
    }
    private val restoreStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun ensureRestored() {
        if (!restoreStarted.compareAndSet(false, true)) return
        val restore = scope.launch { lock.withLock {
            runCatching { Wire.json.decodeFromString<List<ExecutionSubmission>>(submissionFile.openRead().bufferedReader().use { it.readText() }) }
                .onSuccess { saved -> submissions.update { current -> saved.associate { item ->
                    item.requestId to if (bootCount >= 0 && item.bootCount == bootCount) item else item.copy(startedElapsedNs = null)
                } + current } }
            if (historyFile.baseFile.exists()) runCatching {
                Wire.json.decodeFromString<List<ExecutionRecord>>(historyFile.openRead().bufferedReader().use { it.readText() })
            }.onSuccess { saved ->
                saved.forEach { record ->
                    history.putIfAbsent(record.id, record)
                    if (record.status == RunStatus.RUNNING) running.update { if (record.ruleId in it) it else it + (record.ruleId to ExecutionUiState(record.id, unknown = true)) }
                }
                records.value = history.values.sortedByDescending { it.startedAt }
            }.onFailure { readableHistory = false; notice.value = "历史记录读取失败，原文件已保留" }
        } }
        scope.launch { restore.join(); for (ignored in diskWrites) { writeSubmissions(); runCatching { writeHistory() } } }
    }
    @Synchronized fun observe(): AutoCloseable {
        ensureRestored()
        if (observers.incrementAndGet() == 1) observerJob = scope.launch {
            try {
                while (isActive) {
                    refresh()
                    withTimeoutOrNull(if (running.value.isNotEmpty()) 350L else 1800L) { wake.receive() }
                }
            } finally { withContext(NonCancellable) { lock.withLock { disconnectListener() } } }
        }
        return AutoCloseable { if (observers.decrementAndGet() == 0) observerJob?.cancel() }
    }
    private fun disconnectListener() {
        if (protocol >= 2) runCatching { remote?.unregisterExecutionListener(listener) }
        remote = null; binder = null; protocol = 1
    }
    suspend fun detachForReload() = lock.withLock {
        // The retiring server has closed admission and will dispose its listener registry.
        remote=null;binder=null;protocol=1;state.value=RuntimeState()
        running.update{old->old.mapValues{(_,run)->run.copy(unknown=true)}}
    }
    suspend fun refresh() {
        ensureRestored()
        lock.withLock {
        try {
            val next = repo.runtime.value
            if (binder != next?.asBinder()) {
                disconnectListener(); remote = next; binder = next?.asBinder()
                historyReadAt = 0L
                protocol = runCatching { next?.protocolVersion ?: 1 }.getOrDefault(1)
                if (protocol >= 2) next?.registerExecutionListener(listener)
            }
            if (next == null) {
                state.value = RuntimeState()
                running.update { entries -> entries.mapValues { (_, run) -> run.copy(unknown = true) } }
                return@withLock
            }
            state.value = Wire.json.decodeFromString(next.state)
            val now = android.os.SystemClock.elapsedRealtime()
            val stored = if (running.value.isEmpty() && (historyReadAt == 0L || now - historyReadAt >= 30_000L)) {
                repo.history().also { historyReadAt = now }
            } else emptyList()
            val latest = (stored + Wire.json.decodeFromString<List<ExecutionRecord>>(next.records)).toMutableList()
            if (protocol >= 2) {
                latest += Wire.json.decodeFromString<List<ExecutionRecord>>(next.getExecutionRecords(emptyArray()))
                val wanted = running.value.values.mapNotNull { it.executionId }
                if (wanted.isNotEmpty()) latest += Wire.json.decodeFromString<List<ExecutionRecord>>(next.getExecutionRecords(wanted.toTypedArray()))
            }
            latest.forEach { record ->
                val previous = history[record.id]
                if (record.status == RunStatus.RUNNING && previous != null && previous.status != RunStatus.RUNNING) return@forEach
                // Compact terminal queries preserve any detailed steps already received.
                history[record.id] = if (record.steps.isEmpty() && previous != null) record.copy(steps = previous.steps, logs = previous.logs) else record
            }
            running.update { old ->
                val updated = old.toMutableMap()
                latest.filter { it.status == RunStatus.RUNNING && history[it.id]?.status == RunStatus.RUNNING }.forEach { record ->
                    val entry = updated[record.ruleId]
                    if (entry?.executionId == null || entry.executionId == record.id) updated[record.ruleId] =
                        ExecutionUiState(record.id, cancelling = entry?.cancelling == true)
                }
                updated.toMap().forEach { (ruleId, entry) ->
                    val record = entry.executionId?.let(history::get)
                    when {
                        record != null && record.status != RunStatus.RUNNING -> updated.remove(ruleId)
                        entry.executionId != null && entry.executionId !in state.value.running -> {
                            if(latest.none { it.id == entry.executionId }) {
                                // A live runtime confirms it is no longer active, but has no outcome.
                                // Make rerunning possible without inventing success or cancellation.
                                record?.let { history[it.id] = it.copy(status = RunStatus.UNAVAILABLE, error = "运行时不再保留这次执行，最终结果未知") }
                                updated.remove(ruleId)
                            } else updated[ruleId] = entry.copy(unknown = true)
                        }
                        entry.executionId != null -> updated[ruleId] = entry.copy(unknown = false)
                    }
                }
                updated
            }
            // Cancel requested while the submit RPC was still in flight.
            running.value.values.filter { it.cancelling && !it.unknown }.forEach { it.executionId?.let { id -> next.cancel(id) } }
            val visible = history.values.sortedByDescending { it.startedAt }
            val keep = (visible.filter { it.status == RunStatus.RUNNING } + visible.filter { it.status != RunStatus.RUNNING }.take(100)).distinctBy { it.id }
            history.keys.retainAll(keep.map { it.id }.toSet())
            records.value = keep.sortedByDescending { it.startedAt }
            submissions.update { entries -> entries.mapValues { (_, item) ->
                val terminal = item.executionId?.let(history::get)
                if (item.totalDurationNs == null && item.startedElapsedNs != null && terminal != null && terminal.status != RunStatus.RUNNING)
                    item.copy(totalDurationNs = (android.os.SystemClock.elapsedRealtimeNanos() - item.startedElapsedNs).coerceAtLeast(0))
                else item
            } }
            persistSoon()
        } catch (e: CancellationException) { throw e }
        catch (_: Throwable) {
            state.value = RuntimeState()
            running.update { entries -> entries.mapValues { (_, run) -> run.copy(unknown = true) } }
        }
        }
    }
    fun runStored(id: String, actionsOnly: Boolean = false): Job {
        ensureRestored()
        if(actionsOnly)return scope.launch {
            try {run(repo.getRule(id),true).join()}catch(e:Exception){notice.value=e.message.orEmpty()}
        }
        synchronized(this) {
            if(running.value.containsKey(id))return cancelRule(id)
            running.update {it+(id to ExecutionUiState(submitting=true))}
        }
        return scope.launch {
            try {
                check(repo.publish()) { "系统存储未连接" }
                val target=repo.runtime.value ?: error("系统运行时未连接")
                val execution=target.run(id)
                running.update { old->old+(id to ExecutionUiState(execution,cancelling=old[id]?.cancelling==true)) }
                if(running.value[id]?.cancelling==true)target.cancel(execution)
                refresh();wake.trySend(Unit)
            }catch(e:Exception){running.update{it-id};notice.value=e.message.orEmpty()}
        }
    }
    fun run(rule: RuleDefinition, actionsOnly: Boolean = false, waitForConnection: Boolean = false): Job {
        ensureRestored()
        synchronized(this) {
            if (running.value.containsKey(rule.id)) return cancelRule(rule.id)
            running.update { it + (rule.id to ExecutionUiState(submitting = true)) }
        }
        return scope.launch {
            try {
                val definition = if(actionsOnly)rule.actionSnapshot() else rule.copy(hook=null)
                Wire.validateRule(definition)
                val target = repo.runtime.value ?: (if(waitForConnection) withTimeoutOrNull(5000) { repo.runtime.filterNotNull().first() } else null) ?: error("系统运行时未连接")
                check(repo.publish()) { "系统存储未连接" }
                val id = repo.executeDraft(target,definition)
                running.update { old ->
                    val previous = old[rule.id]
                    old + (rule.id to ExecutionUiState(id, cancelling = previous?.cancelling == true))
                }
                if (running.value[rule.id]?.cancelling == true) target.cancel(id)
                refresh(); wake.trySend(Unit)
            } catch (e: Throwable) {
                running.update { it - rule.id }
                notice.value = e.message ?: "提交失败"
            }
        }
    }
    /** Ownership is the monitor's: closing a page cannot cancel the submission or execution. */
    fun submitEditor(ruleId: String, onAlreadyRunning: () -> Unit = {}, definition: suspend () -> RuleDefinition): String {
        ensureRestored()
        val request = ExecutionSubmission(java.util.UUID.randomUUID().toString(), ruleId,
            startedElapsedNs = android.os.SystemClock.elapsedRealtimeNanos(), bootCount = bootCount)
        synchronized(this) {
            val existing = running.value[ruleId]
            if (existing != null) {
                onAlreadyRunning()
                submissions.value.values.lastOrNull { it.ruleId == ruleId && it.error == null && it.totalDurationNs == null }?.let { return it.requestId }
                val attached = request.copy(executionId = existing.executionId, startedElapsedNs = null)
                submissions.update { it + (attached.requestId to attached) }
                return attached.requestId
            }
            running.update { it + (ruleId to ExecutionUiState(submitting = true)) }
            submissions.update { (it + (request.requestId to request)).entries.toList().takeLast(128).associate { entry -> entry.toPair() } }
        }
        scope.launch {
            persistSoon()
            try {
                val rule = definition()
                Wire.validateRule(rule)
                val target = repo.runtime.value ?: error("系统运行时未连接；草稿已保存在本机")
                check(repo.publish()) { "系统存储未连接" }
                val id = repo.executeDraft(target, rule)
                submissions.update { old -> old + (request.requestId to old.getValue(request.requestId).copy(executionId = id)) }
                running.update { old -> old + (ruleId to ExecutionUiState(id, cancelling = old[ruleId]?.cancelling == true)) }
                persistSoon()
                if (running.value[ruleId]?.cancelling == true) target.cancel(id)
                refresh(); wake.trySend(Unit)
            } catch (error: Exception) {
                running.update { it - ruleId }
                submissions.update { old -> old + (request.requestId to old.getValue(request.requestId).copy(error = error.message ?: "提交失败")) }
                persistSoon()
            }
        }
        return request.requestId
    }

    fun cachedDetail(id: String): ExecutionDetail? = detailCache.peek(id)
    suspend fun detail(id: String): ExecutionDetail? { ensureRestored(); return detailCache.get(id) { readDetail(id) } }
    fun resultDrawn(requestId: String, drawnElapsedNs: Long = android.os.SystemClock.elapsedRealtimeNanos()) {
        ensureRestored()
        var changed = false
        submissions.update { all ->
            val item = all[requestId] ?: return@update all
            val start = item.startedElapsedNs ?: return@update all
            if (item.resultVisibleDurationNs != null || item.bootCount != bootCount || bootCount < 0 || drawnElapsedNs < start) return@update all
            changed = true
            all + (requestId to item.copy(resultVisibleDurationNs = drawnElapsedNs - start))
        }
        if (changed) persistSoon()
    }
    private suspend fun readDetail(id: String): ExecutionDetail? = withContext(Dispatchers.IO) {
        require(id.matches(Regex("[A-Za-z0-9_-]{1,128}")))
        val file = AtomicFile(File(detailDirectory, "$id.json"))
        runCatching { Wire.json.decodeFromString<ExecutionDetail>(file.openRead().bufferedReader().use { it.readText() }) }.getOrNull()?.let { return@withContext it }
        val target = repo.runtime.value ?: return@withContext null
        if (target.protocolVersion < 6) return@withContext null
        val encoded = StringBuilder()
        var offset = 0
        do {
            val page = Wire.json.decodeFromString<ExecutionOutputPage>(target.getExecutionOutput(id, offset))
            if (!page.available) return@withContext null
            check(page.data.length <= 4096 && encoded.length + page.data.length <= 2 * 1024 * 1024) { "结果详情超出读取范围" }
            encoded.append(page.data)
            val next = page.nextOffset ?: break
            check(next == offset + page.data.length && next > offset) { "结果分页无效" }
            offset = next
        } while (true)
        val result = Wire.json.decodeFromString<ExecutionDetail>(encoded.toString())
        runCatching {
            val stream = file.startWrite()
            try { stream.write(encoded.toString().toByteArray()); file.finishWrite(stream) }
            catch (error: Throwable) { file.failWrite(stream); throw error }
            val retained = records.value.map { it.id }.toSet() + id
            detailDirectory.listFiles()?.filter { it.extension == "json" && it.nameWithoutExtension !in retained }?.forEach { it.delete() }
        }
        result
    }

    fun cancelRule(ruleId: String): Job {
        ensureRestored()
        running.update { old -> old[ruleId]?.let { old + (ruleId to it.copy(cancelling = true)) } ?: old }
        return scope.launch {
            try {
                val entry = running.value[ruleId] ?: return@launch
                entry.executionId?.let { id -> (repo.runtime.value ?: error("连接已断开，无法取消")).cancel(id) }
                refresh(); wake.trySend(Unit)
            } catch (e: Throwable) { notice.value = e.message ?: "取消失败" }
        }
    }
    fun cancel(record: ExecutionRecord) = scope.launch {
        ensureRestored()
        try { (repo.runtime.value ?: error("系统运行时未连接")).cancel(record.id); refresh() }
        catch (e: Throwable) { notice.value = e.message ?: "取消失败" }
    }
}
