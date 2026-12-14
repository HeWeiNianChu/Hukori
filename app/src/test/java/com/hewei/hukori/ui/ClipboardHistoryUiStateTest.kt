package com.hewei.hukori.ui

import com.hewei.hukori.dialog.ClipboardHistoryUiState
import com.hewei.hukori.ipc.GlobalClipboardDraftStore
import com.hewei.hukori.ipc.GlobalClipboardPort
import com.hewei.hukori.model.*
import kotlinx.coroutines.CoroutineDispatcher
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ClipboardHistoryUiStateTest {
    /** Real I/O completes into this queue; no sleeps or periodic state checks. */
    private class UiQueue : CoroutineDispatcher() {
        private val queue = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { queue.put(block) }
        fun signal() { queue.put(Runnable {}) }
        fun until(done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!done()) {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "UI completion deadline" }
                val next = queue.poll(remaining, TimeUnit.NANOSECONDS) ?: error("No completion event")
                next.run()
            }
        }
    }
    private class Drafts : GlobalClipboardDraftStore {
        @Volatile var value: GlobalClipboardEditorDraft? = null
        val clears = AtomicInteger()
        @Volatile var failSave = false
        override fun load() = value
        override fun save(draft: GlobalClipboardEditorDraft) { check(!failSave) { "draft failed" }; value = draft }
        override fun clear() { value = null; clears.incrementAndGet() }
    }
    private class Port(val ui: UiQueue) : GlobalClipboardPort {
        val subscriptions = AtomicInteger()
        val adds = AtomicInteger()
        val saves = AtomicInteger()
        @Volatile var blockSave: CountDownLatch? = null
        @Volatile var failCopy = false
        @Volatile var readThumbnail: (() -> android.graphics.Bitmap?)? = null
        @Volatile var failUnsubscribe = false
        private var entry = GlobalClipboardEntry(id = "entry-1", seq = 1,
            kind = GlobalClipboardEntryKind.TEXT, text = "saved", createdAt = 1)
        override fun request(request: GlobalClipboardRequest): GlobalClipboardReply = when (request.operation) {
            "add", "edit" -> {
                if (request.operation == "add") adds.incrementAndGet()
                saves.incrementAndGet(); ui.signal()
                blockSave?.let { check(it.await(5, TimeUnit.SECONDS)) }
                entry = entry.copy(text = request.text, label = request.label, pinned = request.pinned,
                    revision = entry.revision + 1)
                GlobalClipboardReply(entries = listOf(entry.listing()), changedCount = 1)
            }
            "copy" -> { check(!failCopy) { "copy failed" }; GlobalClipboardReply() }
            else -> GlobalClipboardReply()
        }
        override fun entry(id: String) = entry
        override fun thumbnail(id: String): android.graphics.Bitmap? = readThumbnail?.invoke()
        override fun observe(changed: (Long) -> Unit): AutoCloseable {
            subscriptions.incrementAndGet()
            return AutoCloseable {
                check(!failUnsubscribe) { "unsubscribe failed" }
                subscriptions.decrementAndGet()
            }
        }
    }
    private fun state(ui: UiQueue, port: Port, drafts: Drafts) =
        ClipboardHistoryUiState(port, ui, drafts) {}.also { ui.until { !it.restoring && !it.loading } }
    private fun close(ui: UiQueue, state: ClipboardHistoryUiState, port: Port) {
        state.close(); ui.until { state.retirement.isCompleted }
        assertEquals(0, port.subscriptions.get())
    }

    @Test fun nestedBackLayersNeverDismissTheNativeSheetUntilTheListIsRestored() {
        val ui = UiQueue(); val port = Port(ui); val drafts = Drafts()
        val state = state(ui, port, drafts)
        try {
            assertTrue(state.canDismiss)
            state.searchVisible = true
            assertFalse(state.canDismiss)
            assertTrue(state.back())
            assertTrue(state.canDismiss)
            state.add()
            state.updateText("unconfirmed")
            assertFalse(state.canDismiss)
            assertTrue(state.back())
            assertEquals("discard", state.confirmation)
            assertFalse(state.canDismiss)
            assertTrue(state.back())
            assertEquals("", state.confirmation)
            assertTrue(state.editing)
            state.discardEditor()
            assertTrue(state.canDismiss)
            assertFalse(state.back())
            state.interactive = false
            assertFalse(state.canDismiss)
            assertTrue(state.back())
        } finally { close(ui, state, port) }
    }

    @Test fun failedDraftPersistenceRetainsSessionUntilExplicitRetrySucceeds() {
        val ui = UiQueue(); val port = Port(ui); val drafts = Drafts()
        val failures = AtomicInteger()
        val state = ClipboardHistoryUiState(port, ui, drafts) { failures.incrementAndGet(); ui.signal() }
        ui.until { !state.restoring && !state.loading }
        drafts.failSave = true
        state.add(); state.updateText("retained draft")
        state.close()
        ui.until { failures.get() >= 2 }
        assertFalse(state.retirement.isCompleted)
        drafts.failSave = false
        close(ui, state, port)
        assertEquals("retained draft", drafts.value?.text)
    }

    @Test fun reconnectDuringFailedCloseSettlesBeforeTheSuccessorLoadsItsDraft() {
        val ui = UiQueue()
        val port = Port(ui)
        val failures = AtomicInteger()
        val attempts = AtomicInteger()
        val oldCallReturned = CountDownLatch(1)
        var saved: GlobalClipboardEditorDraft? = null
        val drafts = object : GlobalClipboardDraftStore {
            override fun load() = saved
            override fun save(draft: GlobalClipboardEditorDraft) {
                val attempt = attempts.incrementAndGet()
                ui.signal()
                when (attempt) {
                    1 -> error("old connection unavailable")
                    2 -> {
                        check(oldCallReturned.await(5, TimeUnit.SECONDS))
                        error("in-flight old connection failed")
                    }
                    else -> saved = draft
                }
            }
            override fun clear() { saved = null }
        }
        val old = ClipboardHistoryUiState(port, ui, drafts) { failures.incrementAndGet(); ui.signal() }
        ui.until { !old.restoring && !old.loading }
        old.add()
        old.updateText("retained across reconnect")
        ui.until { failures.get() == 1 }
        old.close()
        ui.until { attempts.get() == 2 }
        // The ViewModel reconnects the same-user repository and requests close again.
        old.close()
        old.close()
        val next = ClipboardHistoryUiState(port, ui, drafts, listOf(old.retirement)) {}
        try {
            ui.until { !next.loading }
            assertFalse(old.retirement.isCompleted)
            assertTrue(next.restoring)
            oldCallReturned.countDown()
            ui.until { old.retirement.isCompleted && !next.restoring }
            assertEquals(3, attempts.get())
            assertEquals(2, failures.get())
            next.restoreEditor()
            assertEquals("retained across reconnect", next.draftText)
            close(ui, next, port)
        } finally {
            oldCallReturned.countDown()
            old.close()
            next.close()
        }
    }

    @Test fun newEditorWaitsForEveryPreviousSessionToRetire() {
        val ui = UiQueue(); val port = Port(ui); val drafts = Drafts()
        val first = kotlinx.coroutines.Job()
        val second = kotlinx.coroutines.Job()
        val state = ClipboardHistoryUiState(port, ui, drafts, listOf(first, second)) {}
        first.complete()
        ui.until { !state.loading }
        assertTrue(state.restoring)
        drafts.value = GlobalClipboardEditorDraft(text = "last settlement")
        second.complete()
        ui.until { !state.restoring }
        state.restoreEditor()
        assertEquals("last settlement", state.draftText)
        close(ui, state, port)
    }

    @Test fun failedUnsubscribeRetainsSessionUntilExplicitCloseCanReleaseIt() {
        val ui = UiQueue(); val port = Port(ui); val drafts = Drafts()
        val failures = AtomicInteger()
        val state = ClipboardHistoryUiState(port, ui, drafts) { failures.incrementAndGet(); ui.signal() }
        ui.until { !state.restoring && !state.loading && port.subscriptions.get() == 1 }
        port.failUnsubscribe = true
        state.close()
        ui.until { failures.get() >= 2 }
        assertFalse(state.retirement.isCompleted)
        assertEquals(1, port.subscriptions.get())
        port.failUnsubscribe = false
        close(ui, state, port)
    }

    @Test fun thumbnailCompletedAfterCloseCannotRepopulateCacheOrPublishItsBitmap() {
        val ui = UiQueue()
        val port = Port(ui)
        val state = state(ui, port, Drafts())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bitmap = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
        port.readThumbnail = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            bitmap
        }
        val entry = GlobalClipboardEntry(seq = 1, kind = GlobalClipboardEntryKind.IMAGE, createdAt = 1)
        val io = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val read = io.submit<android.graphics.Bitmap?> { state.thumbnail(entry) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            close(ui, state, port)
            release.countDown()
            assertNull(read.get(5, TimeUnit.SECONDS))
            assertNull(state.thumbnail(entry))
        } finally {
            release.countDown()
            io.shutdown()
            assertTrue(io.awaitTermination(5, TimeUnit.SECONDS))
            state.close()
        }
    }

    @Test fun restoredDraftRequiresConfirmationAndDiscardCannotBeResurrected() {
        val ui = UiQueue(); val port = Port(ui); val drafts = Drafts()
        drafts.value = GlobalClipboardEditorDraft(text = "recovered")
        val state = state(ui, port, drafts)
        assertEquals("restore", state.confirmation)
        state.add(); state.save()
        assertFalse(state.editing)
        assertEquals(0, port.adds.get())
        state.restoreEditor()
        assertEquals("recovered", state.draftText)
        state.updateText("changed")
        state.discardEditor()
        close(ui, state, port)
        assertNull(drafts.value)
        state.updateText("late")
        assertEquals("", state.draftText)
    }

    @Test fun closeDuringSuccessfulSaveDrainsTheDraftClearAndDoesNotRunLateUiCallbacks() {
        val ui = UiQueue(); val port = Port(ui); val drafts = Drafts()
        val state = state(ui, port, drafts)
        val release = CountDownLatch(1)
        port.blockSave = release
        state.add(); state.updateText("new content"); state.save()
        ui.until { port.saves.get() == 1 }
        state.close()
        assertFalse(state.retirement.isCompleted)
        state.updateText("late input")
        release.countDown()
        ui.until { state.retirement.isCompleted }
        assertEquals("new content", state.draftText)
        assertNull(drafts.value)
        assertEquals(1, port.adds.get())
        assertEquals(0, port.subscriptions.get())
    }

    @Test fun failedSystemCopyKeepsSavedIdentityAcrossCloseAndReentry() {
        val ui = UiQueue(); val port = Port(ui); val drafts = Drafts()
        val state = state(ui, port, drafts)
        port.failCopy = true
        state.add(); state.updateText("saved once"); state.updateSync(true); state.save()
        ui.until { !state.busy }
        assertTrue(state.editing)
        assertEquals("entry-1", state.editor?.id)
        close(ui, state, port)
        assertEquals("entry-1", drafts.value?.original?.id)
        port.failCopy = false
        val recovered = state(ui, port, drafts)
        recovered.restoreEditor(); recovered.save()
        ui.until { !recovered.busy }
        close(ui, recovered, port)
        assertEquals(1, port.adds.get())
        assertEquals(2, port.saves.get())
        assertNull(drafts.value)
    }
}
