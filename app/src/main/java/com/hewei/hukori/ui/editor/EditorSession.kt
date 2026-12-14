package com.hewei.hukori.ui.editor

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hewei.hukori.data.Repository
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.ScriptDiagnostics
import io.github.rosemoe.sora.text.Content
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Retains the document/undo stack, never a View or Activity. All mutations run on the UI thread. */
class EditorSession : ViewModel() {
    val content = Content()
    val node = MutableStateFlow(ScriptNode(source = ""))
    val preferences = MutableStateFlow(EditorPreferences())
    val notice = MutableStateFlow("")
    val pendingResult = MutableStateFlow<String?>(null)
    val dirty = MutableStateFlow(false)
    val searchHighlight = MutableStateFlow(false)
    val confirmExit = MutableStateFlow(false)
    val diagnostics = MutableStateFlow<List<SourceDiagnostic>>(emptyList())
    val revision = MutableStateFlow(0L)
    val position = MutableStateFlow("1:1")
    val navigationTarget = MutableStateFlow<SourceDiagnostic?>(null)
    val undoState = MutableStateFlow(false to false)
    val hasLongLines = MutableStateFlow(false)
    val contextDescriptors = MutableStateFlow<List<ContextFieldDescriptor>>(emptyList())
    val globalVariableNames = MutableStateFlow<List<String>>(emptyList())
    var selection = intArrayOf(0, 0, 0, 0)
    var scroll = intArrayOf(0, 0)
    var initialized = false; private set
    lateinit var rule: RuleDefinition; private set
    private lateinit var repository: Repository
    private lateinit var draftKey: String
    lateinit var command: com.hewei.hukori.data.CommandEditSession; private set
    private lateinit var originalNode: ScriptNode
    private lateinit var preferencesStore: EditorPreferencesStore
    private var condition = false
    private var expressionIndex = -1
    private var originalExpression: HookExpression? = null
    private val writes = Mutex()
    private var pending: Job? = null
    private var analysis: Job? = null
    private var comparison: Job? = null
    private var checkpointedRevision = -1L
    private var completed = false
    private var contextWords = emptyList<String>()
    val isHookExpression get() = expressionIndex >= 0
    val isCondition get() = condition
    val completionWords get() = contextWords

    private var triggerId: String = ""
    suspend fun initialize(context: Context, repo: Repository, key: String, nodeId: String?, isCondition: Boolean, hookIndex: Int, hookTriggerId: String = "") {
        if (initialized) return
        triggerId = hookTriggerId
        repository = repo; draftKey = key; condition = isCondition; expressionIndex = hookIndex
        preferencesStore = EditorPreferencesStore.get(context)
        val loaded = withContext(Dispatchers.IO) {
            command = repo.edits.obtain(key)
            rule = command.working.value
            val original = if (isHookExpression) {
                originalExpression = (if(triggerId.isEmpty())rule.hook else rule.triggerInstances().find{it.id==triggerId}?.spec?.hook)?.expressions?.getOrNull(hookIndex) ?: error("表达式不存在")
                ScriptNode(id = "expression:$hookIndex", language = Language.MVEL, source = originalExpression!!.expressionMVEL)
            } else NodeTree.find(rule.conditions+rule.actions,requireNotNull(nodeId)) ?: error("节点不存在")
            originalNode = original
            val upstreamContexts = buildList {
                rule.triggerInstances().filter { it.enabled }.forEach { trigger ->
                    addAll(NodeContextRegistry.fields(NodeFragment(CapabilityKind.TRIGGER, trigger = trigger), trigger.component?.let(repo::cachedCapability)))
                }
                if (!isHookExpression) {
                    NodeTree.preceding(rule, original.id).forEach { entry ->
                        addAll(NodeContextRegistry.fields(NodeFragment(entry.kind, node = entry.node), entry.node.component?.let(repo::cachedCapability)))
                    }
                }
            }.distinctBy { it.key }
            contextDescriptors.value = upstreamContexts
            globalVariableNames.value = repo.snapshot.value.globals.keys.sorted()
            contextWords = buildList {
                addAll(upstreamContexts.map { it.key })
                addAll(rule.locals.keys.map { "localVarOf\$$it" })
                addAll((rule.parameters.keys + rule.commandParameters.keys).distinct().map { "argOf\$$it" })
                addAll(repo.snapshot.value.globals.keys.map { "globalVarOf\$$it" })
                addAll((rule.conditions + rule.actions).map { it.outputKey }.filter { it.isNotBlank() })
            }.distinct()
            original
        }
        content.isUndoEnabled = false
        content.insert(0, 0, loaded.source)
        content.isUndoEnabled = true
        refreshLongLines(0,content.lineCount-1)
        node.value = loaded.copy(source = "")
        preferences.value = preferencesStore.preferences.value
        viewModelScope.launch { preferencesStore.preferences.collect { preferences.value = it } }
        initialized = true
        changed()
        dirty.value = false
    }

    suspend fun isModified() = !completed && currentNode() != originalNode
    suspend fun restoreRecovery() {
        repository.edits.nodeEdit(draftKey)?.restoreRecovery() ?: command.restoreRecovery()
        rule = command.working.value
        val restored = if (isHookExpression) originalNode.copy(source = requireNotNull(if (triggerId.isEmpty()) rule.hook else rule.triggerInstances().find { it.id == triggerId }?.spec?.hook).expressions[expressionIndex].expressionMVEL)
            else requireNotNull(NodeTree.find(rule.conditions+rule.actions,originalNode.id))
        originalNode = restored
        content.replace(0, content.length, restored.source)
        node.value = restored.copy(source = "")
        changed(); dirty.value = false
    }
    suspend fun discard() {
        if (completed) return
        completed = true; dirty.value = false; pending?.cancel(); analysis?.cancel(); comparison?.cancel()
        writes.withLock { command.forgetNode(originalNode.id, expressionIndex, triggerId); command.flush() }
        if(!isHookExpression) repository.edits.nodeEdit(draftKey)?.discard()
    }

    fun updateNode(value: ScriptNode) { node.value = value.copy(source = ""); changed() }
    fun refreshLongLines(first:Int,last:Int) {
        for(line in first.coerceAtLeast(0)..last.coerceAtMost(content.lineCount-1)) {
            if(content.getColumnCount(line)>4096){hasLongLines.value=true;return}
        }
        if(hasLongLines.value)hasLongLines.value=(0 until content.lineCount).any{content.getColumnCount(it)>4096}
    }
    fun updatePreferences(value: EditorPreferences) {
        preferences.value = value
        preferencesStore.update(value)
    }

    /** No string conversion, parser, JSON, disk or Binder work in the keystroke callback. */
    fun changed() {
        if (!initialized || completed) return
        revision.value++; dirty.value = true
        comparison?.cancel()
        comparison = viewModelScope.launch {
            val version = revision.value
            val modified = currentNode().canonical() != originalNode.canonical()
            if (!completed && revision.value == version) dirty.value = modified
        }
        diagnostics.value = emptyList()
        pending?.cancel(); analysis?.cancel()
        pending = viewModelScope.launch {
            delay(500)
            try { persist() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { notice.value = e.message ?: "草稿保存失败" }
        }
        analysis = viewModelScope.launch {
            delay(500)
            val version = revision.value
            val snapshot = currentNode()
            val result = withContext(Dispatchers.Default) {
                try { ScriptDiagnostics.check(snapshot.language, snapshot.source) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { listOf(SourceDiagnostic(1, 1, "语法检查暂不可用", warning = true)) }
            }
            if (revision.value == version) diagnostics.value = result
        }
    }

    suspend fun currentNode(): ScriptNode {
        val pair = withContext(Dispatchers.Main.immediate) { node.value to content.copyTextShallow() }
        return try { withContext(Dispatchers.Default) { pair.first.copy(source = pair.second.toString()) } }
        finally { pair.second.release() }
    }

    private suspend fun persist() = writes.withLock {
        if (completed || command.closed) return@withLock
        val version = revision.value
        if (version == checkpointedRevision) return@withLock
        val value = currentNode()
        command.checkpointNode(originalNode, value, condition, expressionIndex, triggerId)
        command.flush()
        checkpointedRevision = version
        if (revision.value == version) dirty.value = value != originalNode
    }

    suspend fun flush() { if (!completed) { pending?.cancel(); persist() } }
    suspend fun flushLocal() { if (!completed) { pending?.cancel(); persist() } }
    fun checkpoint() {
        if (!initialized || completed) return
        // Activity/ViewModel destruction must not cancel a local atomic write already requested.
        checkpoints.launch {
            runCatching { persist() }
                .onFailure { notice.value = it.message ?: "本机草稿保存失败" }
        }
    }

    suspend fun save() {
        val value = currentNode()
        require(value.source.length <= 32768) { "单节点最多 32,768 个字符；修改仍保留" }
        writes.withLock {
            val before = command.working.value
            try {
                command.applyNode(originalNode, value, condition, expressionIndex, triggerId)
                if(!isHookExpression) repository.edits.nodeEdit(draftKey)?.confirm()
                command.flush()
            } catch(error: Exception) {
                if(!command.closed) command.update(before)
                throw error
            }
            completed = true; dirty.value = false; pending?.cancel(); analysis?.cancel()
        }
    }

    fun submit(): String {
        check(!isHookExpression) { "同步表达式需要由目标方法触发" }
        if (repository.executions.running.value.containsKey(rule.id)) return repository.executions.submitEditor(rule.id) { error("执行已在进行中") }
        rule = command.working.value
        val metadata = node.value
        val snapshot = content.copyTextShallow()
        return repository.executions.submitEditor(rule.id, onAlreadyRunning = { snapshot.release() }) {
            val value = try { withContext(Dispatchers.Default) { metadata.copy(source = snapshot.toString()) } } finally { snapshot.release() }
            flush()
            rule.copy(
                name = rule.name.ifBlank { "未命名测试指令" },
                hook = null,
                triggers = emptyList(),
                automatic = false,
                conditions = if (condition) listOf(value) else emptyList(),
                actions = if (condition) emptyList() else listOf(value),
            )
        }.also { pendingResult.value = it }
    }

    suspend fun run() {
        if (repository.executions.running.value.containsKey(rule.id)) repository.executions.cancelRule(rule.id)
        else submit()
    }

    suspend fun showRuntimeError(step: StepRecord): SourceDiagnostic? {
        if (step.nodeId != node.value.id || step.diagnostic == null) return null
        val version = revision.value
        val current = currentNode()
        val digest = withContext(Dispatchers.Default) { ScriptDiagnostics.fingerprint(current.source) }
        return if (version == revision.value && digest == step.sourceDigest) {
            diagnostics.value = listOfNotNull(step.diagnostic)
            step.diagnostic
        } else {
            notice.value = "代码已修改；错误位置属于上次运行的版本"
            null
        }
    }

    companion object { private val checkpoints = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate) }

    override fun onCleared() { pending?.cancel(); analysis?.cancel(); comparison?.cancel() }
}
