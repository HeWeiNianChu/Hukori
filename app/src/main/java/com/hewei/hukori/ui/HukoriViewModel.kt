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
    internal val inputVariables = InputVariableCatalog { owner -> repo.variablePage(owner,metadataOnly=true).values }
    internal val pickerCatalog = CapabilityPickerCatalog(repo::capabilityQuery)
    internal val applicationPickerDraftOpening = RestoredEditorDraftOpening()
    internal val contextMenuDrafts=com.hewei.hukori.data.ContextMenuDrafts(repo)
    internal val downloads = com.hewei.hukori.data.HukoriDownloadManager(app.applicationContext)
    internal val pendingForgetDownloadIds = MutableStateFlow<Set<String>>(emptySet())
    internal val clearedRecordIds = MutableStateFlow<Set<String>>(emptySet())
    internal val lastBackupAtMs = MutableStateFlow<Long?>(null)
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
        try { block() } catch (e: CancellationException) { throw e } catch (e: Throwable) { notice.value = e.message ?: "操作失败" }
    }
    suspend fun refresh() = executions.refresh()
    fun save(rule: RuleDefinition, done: () -> Unit = {}) = work { repo.save(rule); withContext(Dispatchers.Main) { done() } }
    fun delete(id: String, done: () -> Unit = {}) = work { repo.deleteRules(setOf(id)); withContext(Dispatchers.Main) { done() } }
    fun run(rule: RuleDefinition, localTest: Boolean = false) = executions.run(rule)
    fun cancel(record: ExecutionRecord) = executions.cancel(record)
    fun queryScreen() = work {
        val power = getApplication<Application>().getSystemService(android.os.PowerManager::class.java)
        val value = power.isInteractive
        notice.value = "查询结果：$value。启用对应 Hook 后可在记录页查看触发链。"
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
            withContext(Dispatchers.Main) { done(result) }; notice.value = "已找到唯一方法并缓存"
        } finally { app.unbindService(binding) }
    }


}
