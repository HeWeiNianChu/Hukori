package com.hewei.hukori.runtime

import com.hewei.hukori.model.ExternalOccurrenceSnapshot
import com.hewei.hukori.model.ExternalTriggers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** Serializes only local file bookkeeping. Source streams and Binder never run in [files]. */
class ExternalAttachmentCapture(root: File) {
    private val store = ExternalAttachmentStore(root)
    private val files = Mutex()
    private val copying = mutableMapOf<String, Long>()
    private val receiving = mutableSetOf<String>()
    private val completed = mutableSetOf<String>()
    private val revisions = mutableMapOf<String, Long>()
    private var revision = 0L

    suspend fun begin(id: String): Long = files.withLock {
        check(id !in receiving && store.retainedIds().size < 64) { "待释放的分享附件过多" }
        // Reserve before opening an external stream. Concurrent partial files are
        // accounted by their reservation, never counted twice or allowed to oversubscribe.
        val available = 256L * 1024 * 1024 - store.retainedBytes(copying.keys) - copying.values.sum()
        check(available > 0) { "待释放的分享附件过多" }
        val budget = minOf(ExternalTriggers.MAX_ATTACHMENT_BYTES, available)
        store.create(id)
        receiving += id
        copying[id] = budget
        revisions[id] = ++revision
        budget
    }

    fun file(id: String, index: Int): File = store.file(id, index)
    suspend fun copied(id: String) = files.withLock { copying.remove(id); Unit }
    suspend fun submitting(id: String, epoch: String) = files.withLock {
        check(id in receiving)
        store.submitting(id, epoch)
        revisions[id] = ++revision
    }
    suspend fun accepted(id: String) = files.withLock {
        check(id in receiving)
        store.accepted(id)
        revisions[id] = ++revision
    }

    /** A fast terminal receipt must not race the submitter's final marker write. */
    suspend fun complete(id: String) = files.withLock {
        if (id in receiving) completed += id else release(id)
    }
    suspend fun finish(id: String, submitted: Boolean) = files.withLock {
        receiving.remove(id)
        copying.remove(id)
        if (!submitted || id in completed) release(id)
    }

    suspend fun snapshotRevision(): Long = files.withLock { revision }
    suspend fun reconcile(snapshot: ExternalOccurrenceSnapshot, startedAt: Long, current: () -> Boolean): Set<String> = files.withLock {
        if (!current()) return@withLock emptySet()
        // A snapshot started before a newly accepted submission cannot prove that
        // submission absent. Also protect every capture still writing/submitting.
        val protected = receiving + revisions.filterValues { it > startedAt }.keys
        store.reconcile(snapshot, protected).also { released ->
            released.forEach { revisions.remove(it); completed.remove(it) }
        }
    }

    private fun release(id: String) {
        store.release(id)
        revisions.remove(id)
        completed.remove(id)
    }
}
