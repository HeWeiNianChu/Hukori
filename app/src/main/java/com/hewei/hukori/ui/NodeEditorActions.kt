package com.hewei.hukori.ui

import androidx.compose.runtime.*
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.ui.design.LocalHukoriContentActive
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One active editor owns confirmation, cancellation and its navigation completion. */
@Stable internal class NodeEditorActions(
    private val edit: NodeEditSession,
    private val scope: CoroutineScope,
    private val active: () -> Boolean,
    private val finished: (Boolean) -> Unit,
    private val failed: (String) -> Unit,
) {
    private var alive = true
    var busy by mutableStateOf(false); private set
    val acceptsInput get() = alive && active() && !busy && !edit.closed

    fun dispose() { alive = false }
    fun leave() {
        if (!acceptsInput) return
        if (edit.modified) edit.confirmExit.value = true else finish(false)
    }
    fun finish(save: Boolean) {
        if (!acceptsInput) return
        busy = true
        if (!save) edit.confirmExit.value = false
        scope.launch {
            try {
                if (!alive || !active() || edit.closed) { busy = false; return@launch }
                withContext(Dispatchers.IO) { if (save) edit.confirm() else edit.discard() }
                // The edit is closed now; only the still-active renderer may navigate.
                if (alive && active()) finished(save)
            } catch (cancelled: CancellationException) {
                busy = false
                throw cancelled
            } catch (error: Exception) {
                busy = false
                if (alive && active()) failed(error.message ?: "无法完成编辑，修改仍保留")
            }
        }
    }
}

/** Retire a newly acquired draft unless an active page/window accepted ownership.
 * Keep assignment inside NonCancellable: a dispatched return can otherwise lose a draft.
 * Preparation/presentation stays in the caller job, so cancellation still stops that work.
 * The presenter must return immediately after transferring ownership, without suspending. */
internal suspend fun <T : Any> openEditorDraft(
    acquire: suspend () -> T,
    discard: suspend (T) -> Unit,
    present: suspend (T) -> Boolean,
) {
    currentCoroutineContext().ensureActive()
    var pending: T? = null
    var handedOff = false
    var failure: Throwable? = null
    try {
        withContext(NonCancellable) {
            pending = withContext(Dispatchers.IO) { acquire() }
        }
        currentCoroutineContext().ensureActive()
        handedOff = present(requireNotNull(pending))
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        if (!handedOff) pending?.let { draft ->
            try {
                withContext(NonCancellable) { withContext(Dispatchers.IO) { discard(draft) } }
            } catch (cleanup: Throwable) {
                val original = failure
                if (original == null) throw cleanup
                if (original !== cleanup) original.addSuppressed(cleanup)
            }
        }
    }
}

/** A retained owner serializes restoration with cancellation cleanup across recreation.
 * Calls and presentation stay on the UI dispatcher. Only acquisition/cleanup use IO.
 * A restored page may borrow an accepted draft, but must not see an unfinished acquisition. */
internal class RestoredEditorDraftOpening {
    private val opening = Mutex()
    private var closingKey by mutableStateOf<String?>(null)
    private var changingKey by mutableStateOf<String?>(null)
    // Only one application picker can own navigation. Retain one completion across rotation,
    // so its replacement renderer leaves the route instead of creating a new draft.
    private var finishedKey by mutableStateOf<String?>(null)

    fun isClosing(key: String) = closingKey == key
    fun isChanging(key: String) = changingKey == key
    fun isFinished(key: String) = finishedKey == key

    fun <T : Any> findRetained(key: String, find: () -> T?): T? =
        if (opening.isLocked || isClosing(key) || isChanging(key) || isFinished(key)) null else find()

    suspend fun <T : Any> open(
        key: String,
        find: () -> T?,
        acquire: suspend () -> T,
        release: suspend (T) -> Unit,
        present: suspend (T) -> Boolean,
    ) = opening.withLock {
        if (isClosing(key) || isChanging(key) || isFinished(key)) return@withLock
        val retained = find()
        if (retained != null) {
            currentCoroutineContext().ensureActive()
            // The caller is borrowing a draft already owned by the route.
            present(retained)
        } else {
            // Keep the lock until cancelled restoration has released its in-memory owner.
            openEditorDraft(acquire, release, present)
        }
    }

    /** A confirmed recovery decision finishes before another renderer can borrow the draft. */
    suspend fun change(key: String, update: suspend () -> Unit) = withContext(NonCancellable) {
        if (isClosing(key) || isChanging(key) || isFinished(key)) return@withContext
        check(closingKey == null && changingKey == null) { "Another application picker is changing" }
        changingKey = key
        try {
            opening.withLock { withContext(Dispatchers.IO) { update() } }
        } finally {
            changingKey = null
        }
    }

    suspend fun close(key: String, discard: suspend () -> Unit) = withContext(NonCancellable) {
        if (isClosing(key) || isChanging(key) || isFinished(key)) return@withContext
        check(closingKey == null && changingKey == null) { "Another application picker is closing" }
        closingKey = key
        try {
            opening.withLock { withContext(Dispatchers.IO) { discard() } }
            finishedKey = key
        } finally {
            closingKey = null
        }
    }
}

@Composable internal fun rememberNodeEditorActions(
    edit: NodeEditSession,
    enabled: Boolean = true,
    onFinished: (Boolean) -> Unit,
    onError: (String) -> Unit,
): NodeEditorActions {
    val scope = rememberCoroutineScope()
    val active by rememberUpdatedState(enabled && LocalEntryActive.current && LocalHukoriContentActive.current)
    val finished by rememberUpdatedState(onFinished)
    val failed by rememberUpdatedState(onError)
    val actions = remember(edit, scope) { NodeEditorActions(edit, scope, { active }, { finished(it) }, { failed(it) }) }
    DisposableEffect(actions) { onDispose { actions.dispose() } }
    return actions
}

/** A selector callback belongs to the rendering node, including during sheet exit. */
@Composable internal fun rememberNodeApplicationPicker(edit: NodeEditSession, acceptsInput: () -> Boolean): (String) -> Unit {
    val open by rememberUpdatedState(LocalOpenApplicationPicker.current)
    val accepts by rememberUpdatedState(acceptsInput)
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember(edit) { mutableStateOf(true) }
    DisposableEffect(edit) { onDispose { alive = false } }
    return remember(edit) { { key ->
        if(alive && active && !edit.closed && key == edit.key && accepts()) open(key)
    } }
}
