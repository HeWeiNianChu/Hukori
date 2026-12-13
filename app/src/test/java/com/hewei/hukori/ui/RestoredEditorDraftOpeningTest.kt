package com.hewei.hukori.ui

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class RestoredEditorDraftOpeningTest {
    private val key = "picker-v2:restored-test"

    @Test(timeout = 15_000) fun nextRendererWaitsForCancelledAcquisitionToRetire() = runBlocking {
        val gate = RestoredEditorDraftOpening()
        val first = Any()
        val next = Any()
        val retained = AtomicReference<Any?>()
        val created = CompletableDeferred<Unit>()
        val finishAcquiring = CompletableDeferred<Unit>()
        val cleanupStarted = CompletableDeferred<Unit>()
        val finishCleanup = CompletableDeferred<Unit>()
        val acquired = AtomicInteger()
        val released = AtomicInteger()
        val oldPage = launch {
            gate.open(key, retained::get, {
                acquired.incrementAndGet()
                retained.set(first)
                created.complete(Unit)
                withTimeout(5_000) { finishAcquiring.await() }
                first
            }, {
                assertSame(first, it)
                cleanupStarted.complete(Unit)
                withTimeout(5_000) { finishCleanup.await() }
                retained.compareAndSet(it, null)
                released.incrementAndGet()
            }) { error("Cancelled renderer must not present") }
        }
        try {
            created.await()
            oldPage.cancel()
            finishAcquiring.complete(Unit)
            cleanupStarted.await()
            assertNull(gate.findRetained(key, retained::get))
            var presented: Any? = null
            val newPage = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.open(key, retained::get, {
                    acquired.incrementAndGet()
                    retained.set(next)
                    next
                }, { error("Accepted replacement belongs to the new page") }) {
                    presented = it
                    true
                }
            }
            assertNull(presented)
            assertEquals(1, acquired.get())
            finishCleanup.complete(Unit)
            oldPage.join()
            newPage.join()
            assertSame(next, presented)
            assertSame(next, retained.get())
            assertEquals(2, acquired.get())
            assertEquals(1, released.get())
        } finally {
            finishAcquiring.complete(Unit)
            finishCleanup.complete(Unit)
        }
    }

    @Test(timeout = 15_000) fun preparedDraftIsBorrowedWithoutAcquiringOrReleasing() = runBlocking {
        val gate = RestoredEditorDraftOpening()
        val draft = Any()
        assertSame(draft, gate.findRetained(key) { draft })
        val presented = CompletableDeferred<Unit>()
        val page = launch {
            gate.open(key, { draft }, { error("Already prepared") }, { error("Borrowed") }) {
                assertSame(draft, it)
                presented.complete(Unit)
                true
            }
            awaitCancellation()
        }
        presented.await()
        page.cancelAndJoin()
        assertSame(draft, gate.findRetained(key) { draft })
    }

    @Test(timeout = 15_000) fun failedBorrowedPresentationDoesNotRetireTheRouteOwner() = runBlocking {
        val gate = RestoredEditorDraftOpening()
        val draft = Any()
        val result = runCatching {
            gate.open(key, { draft }, { error("Already prepared") }, { error("Borrowed") }) {
                throw IOException("renderer unavailable")
            }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertSame(draft, gate.findRetained(key) { draft })
    }

    @Test(timeout = 15_000) fun cancelledCloseStillFinishesAndReplacementDoesNotReopen() = runBlocking {
        val gate = RestoredEditorDraftOpening()
        val closing = CompletableDeferred<Unit>()
        val finishClose = CompletableDeferred<Unit>()
        val discarded = AtomicInteger()
        val oldPage = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.close(key) {
                closing.complete(Unit)
                withTimeout(5_000) { finishClose.await() }
                discarded.incrementAndGet()
            }
        }
        try {
            closing.await()
            assertTrue(gate.isClosing(key))
            assertNull(gate.findRetained(key) { Any() })
            oldPage.cancel()
            gate.close(key) { error("Duplicate close") }
            val newPage = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.open<Any>(key, { error("Finished route") }, { error("Must not recreate") }, {}) {
                    error("Must return to the parent")
                }
            }
            finishClose.complete(Unit)
            oldPage.join()
            newPage.join()
            assertEquals(1, discarded.get())
            assertFalse(gate.isClosing(key))
            assertTrue(gate.isFinished(key))
        } finally {
            finishClose.complete(Unit)
        }
    }

    @Test(timeout = 15_000) fun failedCloseLetsWaitingRendererBorrowAndRetry() = runBlocking {
        val gate = RestoredEditorDraftOpening()
        val draft = Any()
        val closing = CompletableDeferred<Unit>()
        val failClose = CompletableDeferred<Unit>()
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                gate.close(key) {
                    closing.complete(Unit)
                    withTimeout(5_000) { failClose.await() }
                    throw IOException("recovery index unavailable")
                }
            }
        }
        try {
            closing.await()
            var presented: Any? = null
            val newPage = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.open(key, { draft }, { error("Existing draft remains") }, { error("Borrowed") }) {
                    presented = it
                    true
                }
            }
            assertNull(presented)
            failClose.complete(Unit)
            assertTrue(result.await().exceptionOrNull() is IOException)
            newPage.join()
            assertSame(draft, presented)
            assertFalse(gate.isClosing(key))
            assertFalse(gate.isFinished(key))
            gate.close(key) {}
            assertTrue(gate.isFinished(key))
        } finally {
            failClose.complete(Unit)
        }
    }

    @Test(timeout = 15_000) fun confirmedRecoverySurvivesRotationAndBlocksConcurrentEdits() = runBlocking {
        val gate = RestoredEditorDraftOpening()
        val draft = Any()
        val writing = CompletableDeferred<Unit>()
        val finishWrite = CompletableDeferred<Unit>()
        val written = AtomicInteger()
        val oldPage = launch(start = CoroutineStart.UNDISPATCHED) {
            gate.change(key) {
                writing.complete(Unit)
                withTimeout(5_000) { finishWrite.await() }
                written.incrementAndGet()
            }
        }
        try {
            writing.await()
            oldPage.cancel()
            assertTrue(gate.isChanging(key))
            assertNull(gate.findRetained(key) { draft })
            gate.change(key) { error("Duplicate recovery") }
            gate.close(key) { error("Recovery still owns the draft") }
            val newPage = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.open(key, { draft }, { error("Existing draft remains") }, { error("Borrowed") }) {
                    assertEquals(1, written.get())
                    true
                }
            }
            finishWrite.complete(Unit)
            oldPage.join()
            newPage.join()
            assertFalse(gate.isChanging(key))
            assertFalse(gate.isFinished(key))
            assertSame(draft, gate.findRetained(key) { draft })
        } finally {
            finishWrite.complete(Unit)
        }
    }

    @Test(timeout = 15_000) fun recoveryFailureLeavesTheDecisionRetryable() = runBlocking {
        val gate = RestoredEditorDraftOpening()
        val result = runCatching { gate.change(key) { throw IOException("write unavailable") } }
        assertTrue(result.exceptionOrNull() is IOException)
        assertFalse(gate.isChanging(key))
        assertFalse(gate.isFinished(key))
        var changed = false
        gate.change(key) { changed = true }
        assertTrue(changed)
    }

    @Test(timeout = 15_000) fun finishedVisitDoesNotBlockANewPicker() = runBlocking {
        val gate = RestoredEditorDraftOpening()
        gate.close(key) {}
        val next = "picker-v2:next-visit"
        val draft = Any()
        var presented = false
        gate.open(next, { null }, { draft }, { error("Accepted") }) {
            assertSame(draft, it)
            presented = true
            true
        }
        assertTrue(presented)
        assertFalse(gate.isFinished(next))
    }
}
