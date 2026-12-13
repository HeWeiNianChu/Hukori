package com.hewei.hukori.runtime

import com.hewei.hukori.model.ScriptThread
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*

class LocalRuntimeHostDispatchTest {
    @Test fun jvmScriptsKeepTheSameCallerContractAsSynchronousInvocation() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { caller ->
            LocalRuntimeHost(null,ShellExecutor()).use { host ->
                runBlocking(caller + ScriptOrigin.coroutineContext()) {
                    val owner=Thread.currentThread()
                    for(thread in ScriptThread.entries) {
                        val synchronous=host.onThread(thread,RunToken()) { Thread.currentThread() }
                        assertSame(owner,synchronous)
                        host.scriptSequence(thread) {
                            repeat(2) {
                                host.onThreadSuspending(thread,RunToken()) {
                                    assertSame(synchronous,Thread.currentThread())
                                    assertTrue(ScriptOrigin.active())
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test fun cancellingJvmCallWaitsForRealReturnAndClearsThreadState() {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { caller ->
            LocalRuntimeHost(null,ShellExecutor()).use { host ->
                val entered=CountDownLatch(1)
                val release=CompletableFuture<Unit>()
                val exited=CountDownLatch(1)
                val scope=CoroutineScope(SupervisorJob()+caller)
                val job=scope.launch(ScriptOrigin.coroutineContext()) {
                    try {
                        host.onThreadSuspending(ScriptThread.Default,RunToken()) {
                            entered.countDown()
                            release.join()
                        }
                    } finally { exited.countDown() }
                }
                try {
                    assertTrue(entered.await(5,TimeUnit.SECONDS))
                    job.cancel()
                    assertFalse(job.isCompleted)
                    assertEquals(1L,exited.count)
                    release.complete(Unit)
                    runBlocking { withTimeout(5_000) { job.join() } }
                    assertEquals(0L,exited.count)
                    val clean=CompletableFuture<Boolean>()
                    caller.dispatch(kotlin.coroutines.EmptyCoroutineContext) {
                        clean.complete(!Thread.currentThread().isInterrupted && !ScriptOrigin.active())
                    }
                    assertTrue(clean.get(5,TimeUnit.SECONDS))
                } finally {
                    release.complete(Unit)
                    scope.cancel()
                    runBlocking { withTimeout(5_000) { job.join() } }
                }
            }
        }
    }
}
