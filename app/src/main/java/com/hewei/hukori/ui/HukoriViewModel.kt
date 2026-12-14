package com.hewei.hukori.ui

import android.app.Application
import android.content.*
import android.os.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.discovery.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal data class NoticeEvent(
    val id: Long,
    val message: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
)

class HukoriViewModel(app: Application) : AndroidViewModel(app) {
    val repo = (app as HukoriApplication).repository
    private data class ClipboardSession(val client: com.hewei.hukori.ipc.StoreClient,
        val state: com.hewei.hukori.dialog.ClipboardHistoryUiState,
        val drafts: com.hewei.hukori.data.GlobalClipboardDraftRepository?)
    private val clipboardSessions = HashMap<String, ClipboardSession>()
    private val clipboardRetirements = LinkedHashSet<ClipboardSession>()
    private fun retireClipboard(session: ClipboardSession) {
        clipboardRetirements.removeAll { it.state.retirement.isCompleted }
        clipboardRetirements.add(session)
        session.state.close()
    }
    internal fun clipboardSession(key: String, client: com.hewei.hukori.ipc.StoreClient,
        durableEditor: Boolean, statsOnly: Boolean): com.hewei.hukori.dialog.ClipboardHistoryUiState {
        clipboardSessions[key]?.let { existing ->
            if (existing.client === client) return existing.state
            retireClipboard(existing)
        }
        clipboardRetirements.removeAll { it.state.retirement.isCompleted }
        val preceding = clipboardRetirements.filter { it.state.port.userId == client.user }
        preceding.forEach { it.drafts?.reconnect(client); it.state.close() }
        // A settings/stats session cannot replace the outstanding editor settlement.
        val predecessors = preceding.map { it.state.retirement }
        val drafts = if (durableEditor) com.hewei.hukori.data.GlobalClipboardDraftRepository(client) else null
        val state = com.hewei.hukori.dialog.ClipboardHistoryUiState(
            com.hewei.hukori.data.GlobalClipboardRepository(client), viewModelScope.coroutineContext,
            drafts,
            predecessors, statsOnly, ::postClipboardNotice,
        )
        clipboardSessions[key] = ClipboardSession(client, state, drafts)
        return state
    }
    private fun postClipboardNotice(message: String) = postNotice(message)
    internal fun releaseClipboardSession(key: String, state: com.hewei.hukori.dialog.ClipboardHistoryUiState) {
        if (clipboardSessions[key]?.state === state) {
            val session = requireNotNull(clipboardSessions.remove(key))
            retireClipboard(session)
        }
    }
    override fun onCleared() {
        clipboardSessions.values.forEach(::retireClipboard)
        clipboardSessions.clear()
        clipboardRetirements.forEach { it.state.close() }
        super.onCleared()
    }
    internal val inputVariables by lazy(LazyThreadSafetyMode.NONE) { InputVariableCatalog { owner -> repo.variablePage(owner,metadataOnly=true).values } }
    internal val pickerCatalog by lazy(LazyThreadSafetyMode.NONE) { CapabilityPickerCatalog(repo::capabilityQuery) }
    internal val applicationPickerDraftOpening by lazy(LazyThreadSafetyMode.NONE) { RestoredEditorDraftOpening() }
    internal val contextMenuDrafts by lazy(LazyThreadSafetyMode.NONE) { com.hewei.hukori.data.ContextMenuDrafts(repo) }
    internal val downloads by lazy(LazyThreadSafetyMode.NONE) { com.hewei.hukori.data.HukoriDownloadManager(app.applicationContext) }
    internal val pendingForgetDownloadIds = MutableStateFlow<Set<String>>(emptySet())
    internal val pendingDeleteVariableKeys = MutableStateFlow<Set<String>>(emptySet())
    internal val clearedRecordIds = MutableStateFlow<Set<String>>(emptySet())
    internal val clearedLogCutoffs = MutableStateFlow<Map<String, Long>>(repo.clearedLogCutoffs())
    internal val lastBackupInfo = MutableStateFlow<com.hewei.hukori.data.Repository.SystemBackupInfo?>(repo.systemBackupInfo())
    internal fun clearLogsBefore(ruleId: String, cutoffMs: Long, recordIds: Set<String>) {
        val prev = clearedLogCutoffs.value[ruleId] ?: 0L
        val next = maxOf(prev, cutoffMs)
        repo.setClearedLogCutoffMs(ruleId, next)
        clearedLogCutoffs.value = clearedLogCutoffs.value + (ruleId to next)
        if (recordIds.isNotEmpty()) clearedRecordIds.value = clearedRecordIds.value + recordIds
    }
    private val noticeIdCounter = AtomicLong(0L)
    private val noticeEventChannel = Channel<NoticeEvent>(Channel.BUFFERED)
    internal val noticeEvents = noticeEventChannel.receiveAsFlow()
    val executions = repo.executions
    val state = executions.state
    val records = executions.records
    val notice = executions.notice
    internal fun postNotice(message: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
        if (message.isBlank()) return
        noticeEventChannel.trySend(
            NoticeEvent(
                id = noticeIdCounter.incrementAndGet(),
                message = message,
                actionLabel = actionLabel,
                onAction = onAction,
            ),
        )
    }
    fun work(block: suspend () -> Unit) = viewModelScope.launch(Dispatchers.IO) {
        try { block() } catch (e: CancellationException) { throw e } catch (e: Throwable) { postNotice(e.message ?: "操作失败") }
    }
    suspend fun refresh() = executions.refresh()
    fun save(rule: RuleDefinition, done: () -> Unit = {}) = work { repo.save(rule); withContext(Dispatchers.Main) { done() } }
    fun delete(id: String, done: () -> Unit = {}) = work { repo.deleteRules(setOf(id)); withContext(Dispatchers.Main) { done() } }
    fun run(rule: RuleDefinition, localTest: Boolean = false) = executions.run(rule)
    fun cancel(record: ExecutionRecord) = executions.cancel(record)
    fun queryScreen() = work {
        val power = getApplication<Application>().getSystemService(android.os.PowerManager::class.java)
        val value = power.isInteractive
        postNotice("查询结果：$value。启用对应 Hook 后可在记录页查看触发链。")
    }
    fun discover(spec: HookSpec, done: (HookSpec) -> Unit) = work {
        val app = getApplication<Application>()
        val connection = CompletableDeferred<IDiscovery>()
        val binding = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { connection.complete(IDiscovery.Stub.asInterface(binder)) }
            override fun onServiceDisconnected(name: ComponentName) { connection.completeExceptionally(IllegalStateException("查找进程已退出")) }
        }
        check(app.bindService(Intent(app, DiscoveryService::class.java), binding, Context.BIND_AUTO_CREATE))
        try {
            val service = withTimeout(10000) { connection.await() }
            val result = Wire.json.decodeFromString<HookSpec>(service.resolve(Wire.json.encodeToString(spec)))
            withContext(Dispatchers.Main) { done(result) }; postNotice("已找到唯一方法并缓存")
        } finally { app.unbindService(binding) }
    }


}
