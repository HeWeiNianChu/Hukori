package com.hewei.hukori.data

import android.content.Context
import android.util.AtomicFile
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.ScriptDiagnostics
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.FileNotFoundException
import java.util.concurrent.ConcurrentHashMap

@Serializable data class NodeEditRecovery(val original: ScriptNode, val value: ScriptNode,
    val condition: Boolean = false, val expressionIndex: Int = -1, val triggerId: String = "")
@Serializable data class CommandRecovery(val baseline: RuleDefinition, val working: RuleDefinition,
    val nodes: Map<String, NodeEditRecovery> = emptyMap(), val savedAt: Long = 0L)

internal fun RuleDefinition.editContent() = canonicalEditContent()

/** One transaction spans the command and its child pages. Recovery never publishes a rule. */
class CommandEditStore(private val context: Context, private val repo: Repository) {
    private val sessions = ConcurrentHashMap<String, CommandEditSession>()
    private val directory = File(context.filesDir, "command-edit-recovery").apply { mkdirs() }
    private fun writeEnvelope(key: String, file: AtomicFile, body: String) {
        val finish=repo.imageAssets.stage(mapOf("draft:envelope:$key" to WallpaperAction.referencesInText(body)))
        val stream=file.startWrite()
        try { stream.write(body.toByteArray());file.finishWrite(stream) }
        catch(t:Throwable){file.failWrite(stream);throw t}
        // The envelope is already committed. Index cleanup failure retains the staged union;
        // it must never roll back a successful AtomicFile write.
        finish()
    }
    private fun retireEnvelope(key: String, file: AtomicFile) { file.delete();repo.imageAssets.owner("draft:envelope:$key",emptySet()) }
    private val nodeSessions = ConcurrentHashMap<String, NodeEditSession>()
    fun nodeEdit(key: String): NodeEditSession? = nodeSessions[key]?.takeUnless { it.closed }
    private fun nodeFile(key: String) = AtomicFile(File(directory, ScriptDiagnostics.fingerprint(key) + ".node.json"))
    @Synchronized fun obtainNode(key: String): NodeEditSession? {
        nodeEdit(key)?.let { return it }
        if(!key.startsWith("node-edit:")) return null
        val saved = runCatching { Wire.json.decodeFromString<NodeEditEnvelope>(nodeFile(key).openRead().bufferedReader().use { it.readText() }) }.getOrNull() ?: return null
        val parent = obtain(saved.request.parentKey)
        val original = saved.request.original
        val initialFragment = saved.initial.fragment(original.kind, original.instanceId)
        val native = initialFragment?.takeIf { it == original }?.let(::builtinNativeEditorFragment)
        val initial = if (native == null) saved.initial else
            saved.initial.updateNode(original.kind, original.instanceId) { native }
        // Older envelopes may still contain the reference. Freeze its private
        // native baseline once, so descendant identities survive process restore.
        if (initial != saved.initial) {
            writeEnvelope(key, nodeFile(key), Wire.json.encodeToString(saved.copy(initial = initial)))
        }
        val child = open(key, initial, false)
        if(child.recovery.value == null && parent.recovery.value != null) child.recovery.value = CommandRecovery(initial, initial)
        return NodeEditSession(saved.request, child, parent, repo, saved.parentWorking) { nodeSessions.remove(key); sessions.remove(key); retireEnvelope(key,nodeFile(key)) }.also { nodeSessions[key] = it }
    }
    fun beginNode(parentKey: String, fragment: NodeFragment, insertion: InsertionTarget? = null,
        recentCapability: String = "", branchId:String = "", collectionAddress:String = ""): NodeEditSession {
        val parent = obtain(parentKey)
        val request = NodeEditRequest(parentKey, fragment, insertion, recentCapability,branchId,collectionAddress)
        val key = "node-edit:" + java.util.UUID.randomUUID()
        val current = parent.working.value
        val inserted = if (insertion == null) current else current.placeNode(insertion, fragment)
        // Freeze the native editor view in this private child's baseline/envelope.
        // The parent remains untouched; NodeEditSession returns the original
        // reference until a real edit differs from this initial view.
        val editorFragment = builtinNativeEditorFragment(fragment)
        val initial = if (editorFragment == null) inserted else
            inserted.updateNode(fragment.kind, fragment.instanceId) { editorFragment }
        val file = nodeFile(key)
        writeEnvelope(key,file,Wire.json.encodeToString(NodeEditEnvelope(request, initial, current)))
        val child = try { open(key, initial, false) } catch(t:Throwable) {
            try { retireEnvelope(key,file) } catch(cleanup:Throwable) { t.addSuppressed(cleanup) }
            throw t
        }
        return NodeEditSession(request, child, parent, repo, current) { nodeSessions.remove(key); sessions.remove(key); retireEnvelope(key,file) }.also { nodeSessions[key] = it }
    }
    private val actionLists=ConcurrentHashMap<String,ActionListEditSession>()
    private fun actionListFile(key:String)=AtomicFile(File(directory,ScriptDiagnostics.fingerprint(key)+".actions.json"))
    @Synchronized fun beginActionList(parentKey:String,key:String="action-list:"+java.util.UUID.randomUUID()):ActionListEditSession {
        obtainActionList(key)?.let { return it }
        val parent=obtain(parentKey)
        val saved=ActionListEnvelope(parentKey,parent.working.value)
        val file=actionListFile(key)
        writeEnvelope(key,file,Wire.json.encodeToString(ActionListEnvelope.serializer(),saved))
        return obtainActionList(key)!!
    }
    @Synchronized fun obtainActionList(key:String):ActionListEditSession? {
        actionLists[key]?.takeUnless{it.closed}?.let{return it}
        if(!key.startsWith("action-list:"))return null
        val saved=runCatching{Wire.json.decodeFromString<ActionListEnvelope>(actionListFile(key).openRead().bufferedReader().use{it.readText()})}.getOrNull() ?: return null
        val parent=obtain(saved.parentKey);val child=open(key,saved.initial,false)
        if(child.recovery.value==null && parent.recovery.value!=null)child.recovery.value=CommandRecovery(saved.initial,saved.initial)
        return ActionListEditSession(child,parent,saved.initial){actionLists.remove(key);sessions.remove(key);retireEnvelope(key,actionListFile(key))}.also{actionLists[key]=it}
    }
    fun retireClosed(key:String) { sessions.computeIfPresent(key) { _,session -> session.takeUnless{it.closed} } }
    fun find(key: String): CommandEditSession? = sessions[key]?.takeUnless { it.closed }
    fun open(key: String, initial: RuleDefinition, stored: Boolean): CommandEditSession = sessions.compute(key) { _, existing ->
        existing?.takeUnless { it.closed } ?: CommandEditSession(key, initial, stored, repo,
            AtomicFile(File(directory, ScriptDiagnostics.fingerprint(key) + ".json")),
            File(directory, ScriptDiagnostics.fingerprint(key) + ".migrated"), context)
    }!!
    /** This identity is minted here, so opening it needs neither disk recovery nor legacy IPC.
     * Existing/restored keys must continue through open(), on the IO dispatcher. */
    internal fun createLocalPicker(initial: (String) -> RuleDefinition): CommandEditSession {
        val key = "picker-v2:application-picker:" + java.util.UUID.randomUUID()
        val baseline = initial(key)
        require(baseline.id == key)
        return sessions.compute(key) { _, existing ->
            check(existing == null) { "Duplicate picker identity" }
            CommandEditSession(key, baseline, false, repo,
                AtomicFile(File(directory, ScriptDiagnostics.fingerprint(key) + ".json")),
                File(directory, ScriptDiagnostics.fingerprint(key) + ".migrated"), context,
                readRecovery = false)
        }!!
    }
    fun obtain(key: String): CommandEditSession {
        find(key)?.let { return it }
        if(key.startsWith("action-list:"))return requireNotNull(obtainActionList(key)){"这次动作管理已结束"}.child
        if(key.startsWith("node-edit:")) return requireNotNull(obtainNode(key)) { "这次节点编辑已结束" }.child
        val saved = if (key.startsWith("new-")) null else runCatching { repo.getRule(key) }.getOrNull()
        check(saved != null || key.startsWith("new-")) { "无法读取这条指令" }
        return open(key, saved ?: RuleDefinition(name = "", actions = emptyList(),
            hook = null, automatic = key == "new-rule"), saved != null)
    }
}

class CommandEditSession internal constructor(val key: String, val baseline: RuleDefinition,
    private val stored: Boolean, private val repo: Repository, private val file: AtomicFile,
    private val migrated: File, private val context: Context, private val readRecovery: Boolean = true) {
    internal val persisted get() = stored
    private var expectedBaseline = baseline
    private val images = repo.imageAssets
    private val assetKey = "editor:$key"
    private val baselineImages = WallpaperAction.references(listOf(baseline))
    private var workingImages = baselineImages
    private val mutableWorking = MutableStateFlow(baseline)
    val working = mutableWorking.asStateFlow()
    val recovery = MutableStateFlow<CommandRecovery?>(null)
    val confirmExit = MutableStateFlow(false)
    private val nodes = ConcurrentHashMap<String, NodeEditRecovery>()
    private val writes = Mutex()
    val error = MutableStateFlow("")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, failure -> error.value = failure.message ?: "恢复副本写入失败" })
    private var pending: Job? = null
    @Volatile var closed = false; private set
    // Versioned picker IDs were introduced after recovery moved to AtomicFile. A restored
    // picker still opens its local recovery file, but never probes the remote legacy store.
    private val localPicker = !stored && baseline.id == key && key.startsWith("picker-v2:")
    private val legacyKeys = if (localPicker) linkedSetOf<String>() else linkedSetOf(key)
    private val legacyFiles = linkedSetOf<File>()
    val modified get() = working.value.editContent() != baseline.editContent() || nodes.isNotEmpty()

    init {
        try {
            check(readRecovery || localPicker)
            val local = if (readRecovery) readLocalRecovery() else null
            val candidate = local ?: if (!localPicker && !migrated.exists()) readLegacy() else null
            if (candidate != null && (candidate.working.editContent() != baseline.editContent() || candidate.nodes.isNotEmpty())) recovery.value = candidate
            retainImages(baseline)
        } catch (failure: Exception) {
            scope.cancel()
            throw failure
        }
    }
    private fun readLocalRecovery(): CommandRecovery? {
        val stream = try {
            file.openRead()
        } catch (missing: FileNotFoundException) {
            val base = file.baseFile
            // An inaccessible file, interrupted write or directory is not an empty draft.
            if (base.exists() || File(base.path + ".bak").exists() || File(base.path + ".new").exists() ||
                base.parentFile?.let { it.isDirectory && it.canRead() } != true)
                throw IllegalStateException("无法读取编辑恢复副本，原文件已保留", missing)
            return null
        }
        return try {
            stream.bufferedReader().use { Wire.json.decodeFromString<CommandRecovery>(it.readText()) }
        } catch (failure: Exception) {
            throw IllegalStateException("无法解析编辑恢复副本，原文件已保留", failure)
        }
    }
    private fun readLegacy(): CommandRecovery? {
        val draft = runCatching { repo.loadDraft(key)?.let { Wire.json.decodeFromString<RuleDefinition>(it) } }.getOrNull() ?: baseline
        val recovered = linkedMapOf<String, NodeEditRecovery>()
        fun read(original: ScriptNode, condition: Boolean, expression: Int, triggerId: String = "") {
            val oldKeys = if (expression < 0) listOf("node:${original.id}")
                else listOf("expression:$key:$triggerId:$expression") +
                    if (triggerId.isEmpty()) listOf("expression:$key:$expression") else emptyList()
            legacyKeys += oldKeys
            val oldFiles = oldKeys.map { File(context.filesDir, "editor-drafts/${ScriptDiagnostics.fingerprint(it)}.json") }
            legacyFiles += oldFiles
            val encoded = oldFiles.firstNotNullOfOrNull { old -> runCatching { AtomicFile(old).openRead().bufferedReader().use { it.readText() } }.getOrNull() }
                ?: oldKeys.firstNotNullOfOrNull { old -> runCatching { repo.loadDraft(old) }.getOrNull() } ?: return
            val value = runCatching {
                val json = Wire.json.parseToJsonElement(encoded).jsonObject
                Wire.json.decodeFromJsonElement(ScriptNode.serializer(), json["node"] ?: Wire.json.parseToJsonElement(encoded))
            }.getOrNull() ?: return
            if (value.id == original.id && value != original) recovered[slot(original.id, expression, triggerId)] = NodeEditRecovery(original, value, condition, expression, triggerId)
        }
        draft.conditions.forEach { read(it, true, -1) }; draft.actions.forEach { read(it, false, -1) }
        draft.hook?.expressions?.forEachIndexed { index, expression -> read(ScriptNode(id = "expression:$index", language = Language.MVEL, source = expression.expressionMVEL), false, index) }
        draft.triggers.orEmpty().forEach { trigger -> trigger.spec.hook?.expressions?.forEachIndexed { index, expression ->
            read(ScriptNode(id = "expression:$index", language = Language.MVEL, source = expression.expressionMVEL), false, index, trigger.id)
        } }
        return CommandRecovery(baseline, draft, recovered)
    }
    private fun retainImages(next: RuleDefinition) {
        val recovered=recovery.value
        val roots=runCatching {
            WallpaperAction.references(listOfNotNull(next,expectedBaseline,recovered?.baseline,recovered?.working)) +
                nodes.values.flatMap { WallpaperAction.references(listOf(RuleDefinition(actions=listOf(it.original,it.value)))) }
        }.getOrElse { workingImages }
        workingImages=baselineImages+roots
        images.working(assetKey,workingImages)
    }
    @Synchronized fun transform(change: (RuleDefinition) -> RuleDefinition) {
        check(!closed) { "本次编辑已结束" }
        val next=change(mutableWorking.value);retainImages(next);mutableWorking.value=next
        checkpoint()
    }
    @Synchronized fun update(next: RuleDefinition) {
        check(!closed) { "本次编辑已结束" }
        retainImages(next);mutableWorking.value = next
        checkpoint()
    }
    fun checkpointNode(original: ScriptNode, value: ScriptNode, condition: Boolean, expression: Int, triggerId: String = "") {
        if (closed) return
        val slot = slot(value.id, expression, triggerId)
        if (value == original) nodes.remove(slot) else nodes[slot] = NodeEditRecovery(original, value, condition, expression, triggerId)
        checkpoint()
    }
    fun forgetNode(id: String, expression: Int, triggerId: String = "") { nodes.remove(slot(id, expression, triggerId)); checkpoint() }
    fun applyNode(original: ScriptNode, value: ScriptNode, condition: Boolean, expression: Int, triggerId: String = "") {
        val current = working.value
        val next = applyNode(current, NodeEditRecovery(original, value, condition, expression, triggerId), checkOriginal = true)
        nodes.remove(slot(value.id, expression, triggerId)); update(next)
    }
    private fun applyNode(rule: RuleDefinition, edit: NodeEditRecovery, checkOriginal: Boolean): RuleDefinition {
        if (edit.expressionIndex >= 0) {
            val hook = requireNotNull(if (edit.triggerId.isEmpty()) rule.hook else rule.triggerInstances().find { it.id == edit.triggerId }?.spec?.hook) { "触发器已被移除" }
            val expression = hook.expressions.getOrNull(edit.expressionIndex) ?: error("表达式已被移除")
            if (checkOriginal) check(expression.expressionMVEL == edit.original.source) { "表达式已改变，请重新打开" }
            val changed = hook.copy(expressions = hook.expressions.mapIndexed { index, item ->
                if (index == edit.expressionIndex) item.copy(expressionMVEL = edit.value.source) else item })
            return if (edit.triggerId.isEmpty()) rule.copy(hook = changed)
                else rule.copy(hook = null, automatic = true, triggers = rule.triggerInstances().map {
                    if (it.id == edit.triggerId) it.copy(spec = it.spec.copy(hook = changed)) else it })
        }
        val items = if (edit.condition) rule.conditions else rule.actions
        val previous = NodeTree.find(rule.conditions+rule.actions,edit.value.id) ?: error("节点已被移除")
        if (checkOriginal) check(previous == edit.original) { "节点已改变，请重新打开" }
        return rule.updateNode(if(edit.condition)CapabilityKind.CONDITION else CapabilityKind.ACTION,edit.value.id) { it.copy(node=edit.value) }
    }
    suspend fun restoreRecovery() {
        val candidate = recovery.value ?: return
        // The user explicitly restores a working copy; this still does not publish the command.
        val restored = candidate.nodes.values.fold(candidate.working.commandContent()) { rule, edit -> applyNode(rule, edit, false) }
        if (stored) expectedBaseline = candidate.baseline
        update(restored.commandContent()); recovery.value = null;retainImages(working.value)
        withContext(Dispatchers.IO) { migrated.writeText("2") }
        flush()
    }
    suspend fun declineRecovery() {
        recovery.value = null;retainImages(working.value)
        writes.withLock { withContext(Dispatchers.IO) { clearRecoveryFiles() } }
    }
    fun checkpoint() {
        if (closed || recovery.value != null) return
        retainImages(working.value)
        pending?.cancel()
        pending = scope.launch { delay(500); persist() }
    }
    fun checkpointImmediately() {
        if (closed) return
        pending?.cancel(); scope.launch { persist() }
    }
    private suspend fun persist() = writes.withLock {
        if (closed || recovery.value != null) return@withLock
        val value = CommandRecovery(expectedBaseline, working.value, nodes.toMap(), savedAt = System.currentTimeMillis())
        withContext(Dispatchers.IO) {
            if (!modified) { file.delete();images.owner("draft:$assetKey",emptySet());return@withContext }
            val encoded=Wire.json.encodeToString(value)
            val finish=images.stage(mapOf("draft:$assetKey" to WallpaperAction.referencesInText(encoded)))
            val stream = file.startWrite()
            try { stream.write(encoded.toByteArray()); file.finishWrite(stream) }
            catch (error: Throwable) { file.failWrite(stream); throw error }
            finish()
        }
    }
    suspend fun flush() { pending?.cancel(); persist() }
    suspend fun commit() {
        check(nodes.isEmpty()) { "请先保存或放弃代码页的修改" }
        val value = working.value.commandContent().copy(updatedAt = System.currentTimeMillis())
        Wire.validateRule(value)
        withContext(Dispatchers.IO) {
            if (stored) check(repo.getRule(baseline.id).copy(parameters=emptyMap(),commandParameters=emptyMap()).editContent() == expectedBaseline.copy(parameters=emptyMap(),commandParameters=emptyMap()).editContent()) { "这条指令已在其他位置更新，本次修改仍保留" }
            repo.save(value)
        }
        finish(saved = true)
    }
    /** A cancelled restore has not received a user decision about its recovery file.
     * Only an unpresented, unchanged local picker may retire without deleting that file. */
    internal suspend fun releaseUnpresentedPicker() = withContext(NonCancellable) {
        check(localPicker && !modified) { "Only an unpresented picker can retain its recovery" }
        closed = true
        scope.coroutineContext.job.cancelAndJoin()
        pending = null
        writes.withLock { images.working(assetKey, emptySet()) }
    }

    suspend fun discard() = finish(saved = false)
    private suspend fun finish(saved: Boolean) {
        closed = true; pending?.cancel()
        try { writes.withLock { withContext(Dispatchers.IO) { clearRecoveryFiles() } } }
        catch (failure: Exception) {
            if (!saved) { closed = false; throw failure }
            error.value = "指令已保存，恢复副本清理失败：${failure.message.orEmpty()}"
        }
        finally {
            if (closed) { images.working(assetKey, emptySet()); scope.cancel() }
        }
    }
    private fun clearRecoveryFiles() {
        file.delete()
        if (!localPicker) migrated.writeText("2")
        images.owner("draft:$assetKey",emptySet())
        // Only legacy keys belonging to this command are retired, never other drafts.
        legacyFiles.forEach { AtomicFile(it).delete() }
        legacyKeys.forEach { runCatching { repo.clearDraft(it) } }
    }
    companion object { fun slot(nodeId: String, expression: Int, triggerId: String = "") = if (expression >= 0) (if (triggerId.isEmpty()) "expression:$expression" else "expression:$triggerId:$expression") else "node:$nodeId" }
}
