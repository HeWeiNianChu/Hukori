package com.hewei.hukori.runtime
import com.hewei.hukori.model.ExternalOccurrenceSnapshot
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.UUID
import java.nio.file.Files
class ExternalAttachmentStoreTest {
    @get:Rule val temporary=TemporaryFolder()
    private fun id()=UUID.randomUUID().toString()
    @Test fun uncertainSubmissionIsNotDeletedByAnAbsentSnapshot() {
        val root=temporary.newFolder();val store=ExternalAttachmentStore(root);val id=id()
        store.create(id);store.file(id,0).writeText("owned")
        store.submitting(id,"epoch1")
        assertTrue(store.reconcile(ExternalOccurrenceSnapshot("epoch1",emptyList()),emptySet()).isEmpty())
        assertTrue(store.file(id,0).exists())
        store.accepted(id)
        assertTrue(store.reconcile(ExternalOccurrenceSnapshot("epoch1",listOf(id)),emptySet()).isEmpty())
        assertEquals(setOf(id),store.reconcile(ExternalOccurrenceSnapshot("epoch1",emptyList()),emptySet()))
        assertFalse(store.file(id,0).exists())
    }
    @Test fun newEpochReleasesUnknownOldOwnerButNeverCurrentCapture() {
        val store=ExternalAttachmentStore(temporary.newFolder());val pending=id();val capture=id()
        listOf(pending,capture).forEach { store.create(it);store.file(it,0).writeText("x");store.submitting(it,"old") }
        assertEquals(setOf(pending),store.reconcile(ExternalOccurrenceSnapshot("new",emptyList()),setOf(capture)))
        assertTrue(store.file(capture,0).exists())
    }
    @Test fun pathTraversalAndBorrowedSymlinksAreRejected() {
        val root=temporary.newFolder();val other=temporary.newFolder();val store=ExternalAttachmentStore(root)
        assertThrows(IllegalArgumentException::class.java) { store.file("../secret",0) }
        assertThrows(IllegalArgumentException::class.java) { store.file(id(),16) }
        val id=id();Files.createSymbolicLink(root.resolve(id).toPath(),other.toPath())
        assertThrows(IllegalArgumentException::class.java) { store.file(id,0) }
    }
}
