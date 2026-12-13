package com.hewei.hukori.hook

import com.hewei.hukori.runtime.RunToken
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.util.concurrent.*

class ShareImportCancellationTest {
    @Test fun aBlockedRemoteCancellationNeverBlocksTheCancellingThread() {
        val cleanups = LinkedBlockingQueue<() -> Unit>()
        val entered = CountDownLatch(1)
        val exit = CountDownLatch(1)
        val token = RunToken()
        val order = CopyOnWriteArrayList<String>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            ShareImportCancellation(token, { cleanups.put(it) }) {
                order += "remote"
                entered.countDown()
                check(exit.await(5, TimeUnit.SECONDS))
            }.use { cancellation ->
                cancellation.reader.set(Closeable { order += "reader" })
                cancellation.writer.set(Closeable { order += "writer" })
                token.cancelled = true
                assertEquals(emptyList<String>(), order)
                val work = requireNotNull(cleanups.poll(1, TimeUnit.SECONDS))
                val finished = executor.submit { work() }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertEquals(listOf("reader", "writer", "remote"), order)
                assertFalse(finished.isDone)
                exit.countDown()
                finished.get(2, TimeUnit.SECONDS)
                assertNull(cancellation.reader.get())
                assertNull(cancellation.writer.get())
                token.cancelled = true
                assertTrue(cleanups.isEmpty())
            }
        } finally { exit.countDown(); executor.shutdown(); assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS)) }
    }
    @Test fun closeFailureDoesNotSkipOtherIoOrRemoteCancellation() {
        val cleanups = ArrayList<() -> Unit>()
        val token = RunToken()
        val closed = ArrayList<String>()
        ShareImportCancellation(token, { cleanups += it }) { closed += "remote" }.use { cancellation ->
            cancellation.reader.set(Closeable { closed += "reader"; error("read-close") })
            cancellation.writer.set(Closeable { closed += "writer"; error("write-close") })
            token.cancelled = true
            val failure = assertThrows(IllegalStateException::class.java) { cleanups.single().invoke() }
            assertEquals("read-close", failure.message)
            assertEquals(listOf("write-close"), failure.suppressed.map { it.message })
            assertEquals(listOf("reader", "writer", "remote"), closed)
        }
    }
    @Test fun completedImportsUnregisterTheirCancellationCallback() {
        val cleanups = ArrayList<() -> Unit>()
        val token = RunToken()
        ShareImportCancellation(token, { cleanups += it }) { error("already finished") }.close()
        token.cancelled = true
        assertTrue(cleanups.isEmpty())
    }
}
