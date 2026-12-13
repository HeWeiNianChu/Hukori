package com.hewei.hukori.runtime

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ScriptDispatcherTest {
    @Test fun sameAndDifferentContextsPreserveThreadOriginAndCancellation() {
        val worker = AtomicReference<Thread>()
        Executors.newSingleThreadExecutor { Thread(it,"owned-script-dispatcher").also(worker::set) }.asCoroutineDispatcher().use { selected ->
            for (same in listOf(true,false)) {
                val entered=CompletableFuture<Unit>()
                val release=CountDownLatch(1)
                val cancelled=CountDownLatch(1)
                val exited=CountDownLatch(1)
                val error=AtomicReference<Throwable?>()
                val scope=CoroutineScope(SupervisorJob() + (if(same)selected else Dispatchers.Default))
                val job=scope.launch(ScriptOrigin.coroutineContext()) {
                    try {
                        onScriptDispatcherSuspending(selected,RunToken()) {
                            assertSame("script must use the selected worker",worker.get(),Thread.currentThread())
                            println("SCRIPT_DISPATCH same=$same thread=${Thread.currentThread().name}")
                            assertTrue(ScriptOrigin.active())
                            entered.complete(Unit)
                            release.await()
                        }
                        error.set(AssertionError("cancelled blocking call returned"))
                    } catch(_:CancellationException) { cancelled.countDown() }
                    catch(t:Throwable) { error.set(t);entered.completeExceptionally(t) }
                    finally { exited.countDown() }
                }
                try {
                    entered.get(5,TimeUnit.SECONDS)
                    job.cancel()
                    assertTrue(exited.await(5,TimeUnit.SECONDS))
                    assertEquals(null,error.get())
                    assertEquals(0L,cancelled.count)
                    val reused=CompletableFuture<Boolean>()
                    selected.dispatch(kotlin.coroutines.EmptyCoroutineContext) {
                        reused.complete(!Thread.currentThread().isInterrupted && !ScriptOrigin.active())
                    }
                    assertTrue("worker retained cancellation state",reused.get(5,TimeUnit.SECONDS))
                } finally {
                    release.countDown();scope.cancel()
                    runBlocking { withTimeout(5_000) { job.join() } }
                }
            }
        }
    }

    @Test fun cancellationCannotCompleteAnUninterruptibleCallBeforeActualReturn() {
        Executors.newSingleThreadExecutor { Thread(it,"owned-script-uninterruptible") }.asCoroutineDispatcher().use { selected ->
            val entered=CountDownLatch(1)
            val release=CompletableFuture<Unit>()
            val actualExit=CountDownLatch(1)
            val finished=CountDownLatch(1)
            val scope=CoroutineScope(SupervisorJob()+selected)
            val job=scope.launch {
                try {
                    onScriptDispatcherSuspending(selected,RunToken()) {
                        entered.countDown()
                        try { release.join() } finally { actualExit.countDown() }
                    }
                } finally { finished.countDown() }
            }
            try {
                assertTrue(entered.await(5,TimeUnit.SECONDS))
                job.cancel()
                assertFalse(job.isCompleted)
                assertEquals(1L,actualExit.count)
                assertEquals(1L,finished.count)
                release.complete(Unit)
                assertTrue(finished.await(5,TimeUnit.SECONDS))
                assertEquals(0L,actualExit.count)
                val reused=CompletableFuture<Boolean>()
                selected.dispatch(kotlin.coroutines.EmptyCoroutineContext) { reused.complete(!Thread.currentThread().isInterrupted) }
                assertTrue(reused.get(5,TimeUnit.SECONDS))
            } finally {
                release.complete(Unit);scope.cancel()
                runBlocking { withTimeout(5_000) { job.join() } }
            }
        }
    }
}
