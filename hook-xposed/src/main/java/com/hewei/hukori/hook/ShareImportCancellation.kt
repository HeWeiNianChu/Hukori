package com.hewei.hukori.hook

import com.hewei.hukori.runtime.RunToken
import java.io.Closeable
import java.util.concurrent.atomic.AtomicReference

/** One attachment's borrowed I/O references; the copying scope remains their normal owner. */
internal class ShareImportCancellation(
    token: RunToken,
    cleanup: (() -> Unit) -> Unit,
    cancelProvider: () -> Unit,
) : AutoCloseable {
    val reader = AtomicReference<Closeable?>()
    val writer = AtomicReference<Closeable?>()
    private val registration = token.onCancellation {
        // Closing a provider FD or cancelling a remote provider can block. The controller counts
        // the queued cleanup through its actual exit; the shared deadline thread only enqueues.
        cleanup {
            var failure: Throwable? = null
            fun attempt(block: () -> Unit) { try { block() } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            } }
            attempt { reader.getAndSet(null)?.close() }
            attempt { writer.getAndSet(null)?.close() }
            attempt(cancelProvider)
            failure?.let { throw it }
        }
    }
    override fun close() {
        registration.close()
        // A queued cancellation owns its closure; keep the references until it runs. The .use
        // scopes also close I/O on every exit, so close races rely on the FD stream's idempotence.
    }
}
