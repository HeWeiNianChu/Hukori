package com.hewei.hukori.dialog

import androidx.compose.runtime.*
import com.hewei.hukori.ipc.GlobalClipboardPort
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriUndoController
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.CoroutineContext

/** Owns pending edits and writes beyond an individual row or its exit animation. */
@Stable
class ClipboardHistoryUiState(
    val port: GlobalClipboardPort,
    uiContext: CoroutineContext,
    private val drafts: com.hewei.hukori.ipc.GlobalClipboardDraftStore? = null,
    private val predecessors: List<Job> = emptyList(),
    private val statsOnly: Boolean = false,
    private val report: (String) -> Unit,
) : AutoCloseable {
    private val lifetime = SupervisorJob()
    private val scope = CoroutineScope(uiContext.minusKey(Job) + lifetime)
    private val refreshes = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var alive = true
    var interactive = true
    private var revision = 0L
    private var requestedCount = 50
    private val pendingDeletes = mutableSetOf<String>()
    private val mutations = mutableSetOf<Job>()
    private var closingAttempt: Job? = null
    private var closeRequestedDuringAttempt = false
    private var subscription: AutoCloseable? = null
    private var noticeSequence = 0L
    var notice by mutableStateOf<Pair<Long, String>?>(null); private set
    fun showNotice(message: String) { if (alive) notice = ++noticeSequence to message.take(512) }
    val undo = HukoriUndoController()
    val listState = androidx.compose.foundation.lazy.LazyListState()
    var query by mutableStateOf(GlobalClipboardQuery()); private set
    var reply by mutableStateOf<GlobalClipboardReply?>(null); private set
    var entries by mutableStateOf(emptyList<GlobalClipboardEntry>()); private set
    var hidden by mutableStateOf(emptySet<String>()); private set
    var selected by mutableStateOf(emptySet<String>()); private set
    var error by mutableStateOf(""); private set
    var busy by mutableStateOf(false); private set
    var loading by mutableStateOf(true); private set
    private var searchShown by mutableStateOf(false)
    var searchVisible: Boolean
        get() = searchShown
        set(value) { if (alive && interactive && !busy && !restoring) searchShown = value }
    var editor by mutableStateOf<GlobalClipboardEntry?>(null); private set
    var editing by mutableStateOf(false); private set
    var draftText by mutableStateOf(""); private set
    var draftLabel by mutableStateOf(""); private set
    var draftPinned by mutableStateOf(false); private set
    var syncSystem by mutableStateOf(false); private set
    var confirmation by mutableStateOf("")
        private set
    fun confirm(value: String) { if (alive && interactive && !busy && !restoring) confirmation = value }
    var restoring by mutableStateOf(drafts != null || predecessors.isNotEmpty()); private set
    private var recovered: GlobalClipboardEditorDraft? = null
    private val draftWrites = Channel<GlobalClipboardEditorDraft?>(Channel.CONFLATED)
    private var unsettledDraft: GlobalClipboardEditorDraft? = null
    private var draftPending = false
    private suspend fun settleDraft() {
        if (!draftPending) return
        val value = unsettledDraft
        withContext(Dispatchers.IO) { if (value == null) drafts?.clear() else drafts?.save(value) }
        draftPending = false
        unsettledDraft = null
    }
    private val draftWriter = scope.launch {
        try {
            predecessors.joinAll()
            val restored = withContext(Dispatchers.IO) { drafts?.load() }
            if (alive && restored != null) { recovered = restored; confirmation = "restore" }
        } catch (failure: Throwable) {
            if (alive) error = failure.message ?: "无法恢复剪贴板草稿"
        } finally { restoring = false }
        for (draft in draftWrites) {
            unsettledDraft = draft
            draftPending = true
            try { settleDraft() }
            catch (failure: Throwable) { report(failure.message ?: "草稿未保存") }

        }
    }
    private fun persistEditor() {
        if (editing && alive && drafts != null) draftWrites.trySend(
            GlobalClipboardEditorDraft(editor, draftText, draftLabel, draftPinned, syncSystem))
    }
    fun updateText(value: String) { if (canEdit() && value.length <= GlobalClipboardLimits.TEXT_CHARS) { draftText = value; persistEditor() } }
    fun updateLabel(value: String) { if (canEdit() && value.length <= 256) { draftLabel = value; persistEditor() } }
    fun updatePinned(value: Boolean) { if (canEdit()) { draftPinned = value; persistEditor() } }
    fun updateSync(value: Boolean) { if (canEdit()) { syncSystem = value; persistEditor() } }
    private fun canEdit() = alive && interactive && editing && !busy && !restoring && confirmation.isEmpty()
    fun restoreEditor() {
        if (!alive || !interactive || busy || restoring) return
        val draft = recovered ?: return
        editor = draft.original; draftText = draft.text; draftLabel = draft.label
        draftPinned = draft.pinned; syncSystem = draft.syncSystem
        recovered = null; confirmation = ""; editing = true
    }
    val dirtyEditor get() = draftText != editor?.text.orEmpty() ||
        draftLabel != editor?.label.orEmpty() || draftPinned != (editor?.pinned ?: false) || syncSystem
    val editable get() = editor == null || editor?.kind in setOf(GlobalClipboardEntryKind.TEXT, GlobalClipboardEntryKind.LINK, GlobalClipboardEntryKind.HTML)

    private val iconGuard = Any()
    private val icons = object : android.util.LruCache<String, android.graphics.Bitmap>(256 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.allocationByteCount
    }
    private val missingIcons = LinkedHashSet<String>()
    private var iconContext: android.content.Context? = null
    private var iconReceiver: android.content.BroadcastReceiver? = null
    fun sourceIcon(context: android.content.Context, packageName: String, pixels: Int): android.graphics.Bitmap? {
        if (packageName.isEmpty()) return null
        synchronized(iconGuard) {
            if (!alive) return null
            if (iconContext == null) {
                val target = port.iconContext(context)
                val receiver = object : android.content.BroadcastReceiver() {
                    override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                        synchronized(iconGuard) { icons.evictAll(); missingIcons.clear() }
                    }
                }
                val filter = android.content.IntentFilter().apply {
                    addAction(android.content.Intent.ACTION_PACKAGE_ADDED)
                    addAction(android.content.Intent.ACTION_PACKAGE_REMOVED)
                    addAction(android.content.Intent.ACTION_PACKAGE_CHANGED)
                    addDataScheme("package")
                }
                @Suppress("UnspecifiedRegisterReceiverFlag")
                target.registerReceiver(receiver, filter)
                iconContext = target
                iconReceiver = receiver
            }
            val key = "$packageName:$pixels"
            icons.get(key)?.let { return it }
            if (key in missingIcons) return null
            val bitmap = runCatching {
                val drawable = requireNotNull(iconContext).packageManager.getApplicationIcon(packageName)
                android.graphics.Bitmap.createBitmap(pixels, pixels, android.graphics.Bitmap.Config.ARGB_8888).also {
                    drawable.setBounds(0, 0, pixels, pixels)
                    drawable.draw(android.graphics.Canvas(it))
                }
            }.getOrNull()
            if (bitmap == null) {
                if (missingIcons.size >= 64) missingIcons.remove(missingIcons.first())
                missingIcons.add(key)
            } else icons.put(key, bitmap)
            return bitmap
        }
    }

    private val thumbnails = object : android.util.LruCache<String, android.graphics.Bitmap>(1024 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap) = value.allocationByteCount
    }
    fun thumbnail(entry: GlobalClipboardEntry): android.graphics.Bitmap? {
        if (!alive) return null
        val key = "${entry.id}:${entry.updatedAt}"
        synchronized(thumbnails) { thumbnails.get(key)?.let { return it } }
        val decoded = port.thumbnail(entry.id)
        return synchronized(thumbnails) {
            if (alive) decoded?.also { thumbnails.put(key, it) } else null
        }
    }

    private val reader = scope.launch {
        for (ignored in refreshes) {
            val ticket = revision
            val requestedQuery = query
            val count = requestedCount
            loading = true
            try {
                val result = withContext(Dispatchers.IO) {
                    var page = port.request(GlobalClipboardRequest(operation = if (statsOnly) "stats" else "list", query = requestedQuery, limit = 50)).checked()
                    val generation = page.generation
                    val rows = page.entries.toMutableList()
                    while (rows.size < count && page.nextOffset != null) {
                        page = port.request(GlobalClipboardRequest(query = requestedQuery,
                            offset = requireNotNull(page.nextOffset), limit = minOf(50, count - rows.size))).checked()
                        check(page.generation == generation) { "历史已变化，正在重新读取" }
                        rows += page.entries
                    }
                    page.copy(entries = rows.toList())
                }
                if (alive && ticket == revision) {
                    reply = result
                    entries = result.entries
                    selected = selected.intersect(entries.mapTo(HashSet()) { it.id })
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) {
                if (alive && ticket == revision) {
                    error = when (val message = failure.message) {
                        "clipboard_unavailable" -> "系统剪贴板服务尚未连接，请检查应弦模块是否已加载。"
                        null -> "无法读取剪贴板历史"
                        else -> message
                    }
                }
            }
            finally { if (alive && ticket == revision) loading = false }
        }
    }
    private val observer = scope.launch {
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                // Store ownership before crossing a cancellable dispatcher boundary.
                subscription = port.observe { refreshes.trySend(Unit) }
            }
            awaitCancellation()
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Throwable) { if (alive) error = failure.message ?: "剪贴板订阅已断开" }
        finally {
            withContext(NonCancellable + Dispatchers.IO) {
                try { subscription?.close(); subscription = null }
                catch (failure: Throwable) { report(failure.message ?: "剪贴板订阅尚未释放") }
            }
        }
    }
    init { refreshes.trySend(Unit) }

    fun refresh(clearError: Boolean = true) { if (alive) { if (clearError) error = ""; revision++; refreshes.trySend(Unit) } }
    fun filter(value: GlobalClipboardQuery) { if (alive && interactive) { query = value; requestedCount = 50; selected = emptySet(); refresh() } }
    fun more() { if (alive && !loading) reply?.nextOffset?.let { requestedCount = minOf(5100, requestedCount + 50); refresh() } }
    fun select(id: String) { if (alive && interactive && !busy) selected = if (id in selected) selected - id else (selected + id).take(100).toSet() }
    fun clearSelection() { selected = emptySet() }
    fun showError(message: String) { if (alive) error = message }

    private fun <T> mutate(work: () -> T, finished: (T) -> Unit = {}, settled: (T) -> Unit = {}) {
        if (!alive || !interactive || busy || restoring) return
        busy = true
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = withContext(Dispatchers.IO) { work() }
                settled(result)
                if (alive) { error = ""; finished(result); refresh(clearError = false) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Throwable) { report(failure.message ?: "剪贴板操作失败"); if (alive) error = failure.message ?: "剪贴板操作失败" }
            finally { if (alive) busy = false }
        }
        mutations.add(job)
        job.invokeOnCompletion { mutations.remove(job) }
        job.start()
    }
    fun copy(id: String) = mutate({ port.request(GlobalClipboardRequest(operation = "copy", id = id)).checked() }, { report("已复制到剪贴板") })
    fun pin(ids: Collection<String>, pinned: Boolean) {
        val targets = ids.take(100)
        mutate({ targets.forEach { port.request(GlobalClipboardRequest(operation = "pin", id = it, pinned = pinned)).checked() } }, { clearSelection() })
    }
    fun configure(settings: GlobalClipboardSettings, finished: () -> Unit = {}) {
        val original = reply?.settings ?: return
        mutate({ port.request(GlobalClipboardRequest(operation = "settings", settings = settings,
            expectedSettings = original)).checked() }, { updated -> reply = updated; finished() })
    }
    fun deduplicate() = mutate({ port.request(GlobalClipboardRequest(operation = "deduplicate", keepPinnedFirst = true)).checked() }, { report("已整理重复内容") })
    fun clear(includePinned: Boolean) = mutate({ port.request(GlobalClipboardRequest(operation = "clear", includePinned = includePinned)).checked() }, {
        confirmation = ""; clearSelection()
    })

    fun delete(ids: Collection<String>) {
        if (!alive || !interactive || busy || restoring) return
        val targets = ids.take(100).toSet()
        if (targets.isEmpty()) return
        undo.commitPending()
        pendingDeletes.addAll(targets)
        hidden = hidden + targets
        clearSelection()
        undo.showUndo("已删除 ${targets.size} 条内容", onUndo = {
            pendingDeletes.removeAll(targets); hidden = hidden - targets
        }, onCommit = { commitDelete(targets) })
    }
    private fun commitDelete(ids: Set<String>) {
        if (!pendingDeletes.removeAll(ids)) return
        // This child is drained on close, so leaving the page cannot cancel a committed delete.
        scope.launch {
            try {
                withContext(Dispatchers.IO) { port.request(GlobalClipboardRequest(operation = "delete", ids = ids.toList(), includePinned = true)).checked() }
                if (alive) { entries = entries.filterNot { it.id in ids }; hidden = hidden - ids; refresh() }
            } catch (failure: Throwable) {
                report(failure.message ?: "删除失败，内容已保留")
                if (alive) { hidden = hidden - ids; error = failure.message ?: "删除失败"; refresh(clearError = false) }
            }
        }
    }
    fun add() {
        if (!alive || !interactive || busy || restoring || confirmation.isNotEmpty()) return
        editor = null; draftText = ""; draftLabel = ""; draftPinned = false; syncSystem = false; editing = true
        persistEditor()
    }
    fun edit(id: String) = mutate({ port.entry(id) }, { value ->
        editor = value; draftText = value.text; draftLabel = value.label; draftPinned = value.pinned
        syncSystem = false; editing = true
        persistEditor()
    })
    fun leaveEditor() { if (!alive || !interactive || busy || restoring) return; if (dirtyEditor) confirmation = "discard" else discardEditor() }
    fun discardEditor() {
        if (!alive || !interactive || busy || restoring) return
        finishEditor()
    }
    private fun finishEditor() {
        editing = false; editor = null; recovered = null
        draftText = ""; draftLabel = ""; draftPinned = false; syncSystem = false; confirmation = ""
        draftWrites.trySend(null)
    }
    fun save() {
        if (!canEdit()) return
        val original = editor
        val text = draftText
        val label = draftLabel
        val pinned = draftPinned
        val sync = syncSystem
        mutate({
            val response = port.request(GlobalClipboardRequest(operation = if (original == null) "add" else "edit",
                id = original?.id.orEmpty(), text = text, label = label, pinned = pinned,
                updatePinned = true, expectedEntryRevision = original?.revision ?: -1)).checked()
            val saved = response.entries.firstOrNull() ?: error("条目已被删除，请重新打开")
            val failure = if (sync) runCatching {
                port.request(GlobalClipboardRequest(operation = "copy", id = saved.id)).checked()
            }.exceptionOrNull() else response.message.takeIf(String::isNotEmpty)?.let(::IllegalStateException)
            saved to failure
        }, { (saved, failure) ->
            // History is already committed even if system publication fails. Retain its
            // identity/revision so another confirmation cannot add a duplicate entry.
            if (failure == null) finishEditor()
            else {
                editor = saved.copy(text = text, label = label, pinned = pinned, bodyComplete = false)
                error = "历史已保存，但写入系统剪贴板失败：${failure.message.orEmpty()}"
                report(error)
            }
        }, settled = { (saved, failure) ->
            // A close waits for this durable settlement, while late UI callbacks stay disabled.
            draftWrites.trySend(if (failure == null) null else GlobalClipboardEditorDraft(
                saved.copy(text = text, label = label, pinned = pinned, bodyComplete = false), text, label, pinned, sync))
        })
    }
    /** Only the bare list may let the native sheet animate all the way off screen. */
    val canDismiss: Boolean get() = alive && interactive && !busy && !restoring &&
        confirmation.isEmpty() && !editing && selected.isEmpty() && !searchVisible && query.text.isEmpty()

    fun back(): Boolean = when {
        !alive || !interactive || busy || restoring -> true
        confirmation == "restore" -> { discardEditor(); true }
        confirmation.isNotEmpty() -> { confirmation = ""; true }
        editing -> { leaveEditor(); true }
        selected.isNotEmpty() -> { clearSelection(); true }
        searchVisible || query.text.isNotEmpty() -> { searchVisible = false; filter(query.copy(text = "")); true }
        else -> false
    }
    val retirement: Job get() = lifetime
    fun whenClosed(done: () -> Unit) { lifetime.invokeOnCompletion { done() } }
    override fun close() {
        if (alive) {
            undo.commitPending()
            alive = false; interactive = false
            reader.cancel(); observer.cancel(); refreshes.close()
            synchronized(thumbnails) { thumbnails.evictAll() }
        }
        if (lifetime.isCompleted) return
        if (closingAttempt != null) {
            // Reconnection can arrive while an old Binder call is still failing.
            // Coalesce explicit close requests and consume them after that attempt exits.
            closeRequestedDuringAttempt = true
            return
        }
        val attempt = scope.launch(start = CoroutineStart.LAZY) {
            try {
                mutations.toList().joinAll()
                observer.join()
                withContext(Dispatchers.IO) {
                    subscription?.close(); subscription = null
                    synchronized(iconGuard) {
                        iconReceiver?.let { receiver -> requireNotNull(iconContext).unregisterReceiver(receiver) }
                        iconReceiver = null; iconContext = null; icons.evictAll(); missingIcons.clear()
                    }
                }
                draftWrites.close()
                draftWriter.join()
                settleDraft()
                closeRequestedDuringAttempt = false
                lifetime.complete()
            } catch (failure: Throwable) {
                report(failure.message ?: "剪贴板会话资源尚未释放")
                // Retain the receiver/context and lifetime for an explicit close retry.
            }
        }
        closingAttempt = attempt
        attempt.invokeOnCompletion {
            closingAttempt = null
            if (closeRequestedDuringAttempt) {
                closeRequestedDuringAttempt = false
                close()
            }
        }
        attempt.start()
    }

}

internal fun GlobalClipboardReply.checked(): GlobalClipboardReply = apply { check(error.isEmpty()) { error } }
