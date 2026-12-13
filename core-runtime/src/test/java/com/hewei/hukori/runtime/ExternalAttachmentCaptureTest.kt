package com.hewei.hukori.runtime

import com.hewei.hukori.model.ExternalOccurrenceSnapshot
import com.hewei.hukori.model.ExternalTriggers
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID

class ExternalAttachmentCaptureTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun id() = UUID.randomUUID().toString()

    @Test fun heldSourceDoesNotBlockAnotherCaptureOrCompletedCleanup() = runBlocking {
        val files = ExternalAttachmentCapture(temporary.newFolder())
        val first = id(); val second = id()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val worker = launch {
            files.begin(first)
            try {
                files.file(first,0).writeText("partial")
                entered.complete(Unit)
                release.await() // models the source read outside the bookkeeping lock
            } finally { withContext(NonCancellable) { files.finish(first,false) } }
        }
        try {
            entered.await()
            withTimeout(2000) {
                assertEquals(ExternalTriggers.MAX_ATTACHMENT_BYTES,files.begin(second))
                files.file(second,0).writeText("complete")
                files.copied(second); files.submitting(second,"epoch"); files.accepted(second)
                files.finish(second,true); files.complete(second)
                assertFalse(files.file(second,0).exists())
                assertTrue(files.file(first,0).exists())
            }
        } finally { release.complete(Unit); worker.join() }
        assertFalse(files.file(first,0).exists())
    }

    @Test fun staleSnapshotCannotDeleteANewerAcceptedSubmission() = runBlocking {
        val files = ExternalAttachmentCapture(temporary.newFolder()); val id=id()
        files.begin(id); files.file(id,0).writeText("owned"); files.copied(id)
        val before=files.snapshotRevision()
        files.submitting(id,"epoch"); files.accepted(id); files.finish(id,true)
        val absent=ExternalOccurrenceSnapshot("epoch",emptyList())
        assertTrue(files.reconcile(absent,before){true}.isEmpty())
        assertTrue(files.file(id,0).exists())
        assertTrue(files.reconcile(absent,files.snapshotRevision()){false}.isEmpty())
        assertEquals(setOf(id),files.reconcile(absent,files.snapshotRevision()){true})
    }

    @Test fun concurrentReservationsAreBoundedAndEarlyReceiptWaitsForSubmitter() = runBlocking {
        val files=ExternalAttachmentCapture(temporary.newFolder()); val ids=List(4){id()}
        ids.forEach { assertEquals(ExternalTriggers.MAX_ATTACHMENT_BYTES,files.begin(it)) }
        assertTrue(runCatching { files.begin(id()) }.isFailure)
        val first=ids.first(); files.file(first,0).writeText("owned")
        files.copied(first); files.submitting(first,"epoch")
        files.complete(first)
        assertTrue(files.file(first,0).exists())
        files.accepted(first); files.finish(first,true)
        assertFalse(files.file(first,0).exists())
        val next=id();assertEquals(ExternalTriggers.MAX_ATTACHMENT_BYTES,files.begin(next))
        (ids.drop(1)+next).forEach { files.finish(it,false) }
    }
}
