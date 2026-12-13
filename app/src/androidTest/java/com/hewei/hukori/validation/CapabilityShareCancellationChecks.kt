package com.hewei.hukori.validation

import android.content.Context
import android.net.Uri
import android.os.*
import com.hewei.hukori.runtime.RunToken
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference

/** Executes the production cancellation owner against an owned cross-process provider. */
object CapabilityShareCancellationChecks {
    fun run(context: Context, directory: File): JSONArray {
        check(context.packageName == CapabilityBatchOwnedChecks.PACKAGE)
        val resolver = context.contentResolver
        val endpoint = Uri.parse("content://${context.packageName}.test.blocking-share")
        val type = Class.forName("com.hewei.hukori.hook.ShareImportCancellation", true, context.classLoader)
        val constructor = type.declaredConstructors.single { it.parameterCount == 3 }.apply { isAccessible = true }
        val getReader = type.getDeclaredMethod("getReader").apply { isAccessible = true }
        val results = JSONArray()
        for (mode in listOf("open", "read")) {
            val nonce = System.nanoTime().toString()
            val entered = CountDownLatch(1)
            val enteringRead = CountDownLatch(1)
            val source = CompletableFuture<Throwable>()
            val cleanups = ArrayBlockingQueue<() -> Unit>(1)
            val workerThreads = CapabilityOwnedThreads()
            val cleanup = Executors.newSingleThreadExecutor(workerThreads.factory("HukoriShareCancelCheck"))
            val signal = CancellationSignal()
            val token = RunToken()
            val enqueue: ((() -> Unit) -> Unit) = { check(cleanups.offer(it)) }
            val cancelProvider: () -> Unit = { signal.cancel() }
            val owner = constructor.newInstance(token, enqueue, cancelProvider) as AutoCloseable
            @Suppress("UNCHECKED_CAST") val reader = getReader.invoke(owner) as AtomicReference<Closeable?>
            var reserved = false
            var worker: Thread? = null
            var cleanupResult: Future<*>? = null
            var failure: Throwable? = null
            val row = JSONObject().put("id", "production-share-cancellation-$mode").put("passed", false)
            try {
                val value = requireNotNull(resolver.call(endpoint, "reserve", nonce, Bundle().apply {
                    putString("mode", mode)
                    putParcelable("entered", CapabilityOwnedCallbacks.entered(entered))
                }))
                reserved = true
                val uri = Uri.parse(requireNotNull(value.getString("uri")))
                worker = Thread({
                    try {
                        val fd = requireNotNull(resolver.openFileDescriptor(uri, "r", signal))
                        ParcelFileDescriptor.AutoCloseInputStream(fd).use { input ->
                            reader.set(input)
                            token.check()
                            check(mode == "read" && input.read() == 42)
                            enteringRead.countDown()
                            val unexpected = input.read()
                            error("Blocked read unexpectedly returned $unexpected")
                        }
                    } catch (error: Throwable) { source.complete(error) }
                    finally { reader.set(null) }
                }, "HukoriShareSourceCheck").apply { start() }
                if (!entered.await(3, TimeUnit.SECONDS))
                    throw IllegalStateException("Owned provider was never entered", source.getNow(null))
                if (mode == "read") {
                    check(enteringRead.await(3, TimeUnit.SECONDS))
                    // Complete the required cross-process writer-open observation before
                    // sampling the reader. Sampling immediately after countDown can catch
                    // the reader in the latch notification itself, before its next read.
                    val beforeCancel = requireNotNull(resolver.call(endpoint, "status", nonce, null))
                    check(beforeCancel.getBoolean("writerOpen"))
                    check(beforeCancel.getInt("uid") != Process.myUid())
                    val stack = worker.stackTrace
                    row.put("stackBeforeCancel", JSONArray(stack.map { it.toString() }))
                    check(stack.any { it.className == "libcore.io.IoBridge" && it.methodName == "read" }) {
                        "Inconclusive: one stack snapshot did not prove the actual blocking read"
                    }
                }
                val start = System.nanoTime()
                token.cancelled = true
                row.put("cancelRequestNanos", System.nanoTime() - start)
                // The real cancellation callback only enqueues. A separate owned worker performs
                // the potentially blocking stream/remote cleanup, exactly as the host does.
                val work = requireNotNull(cleanups.poll(1, TimeUnit.SECONDS))
                cleanupResult = cleanup.submit(Runnable { work() })
                val error = source.get(5, TimeUnit.SECONDS)
                cleanupResult.get(5, TimeUnit.SECONDS)
                worker.join(3000)
                check(!worker.isAlive && cleanups.isEmpty() && reader.get() == null)
                val state = requireNotNull(resolver.call(endpoint, "status", nonce, null))
                check(state.getInt("uid") != Process.myUid()) { "Provider did not cross the owned UID boundary" }
                if (mode == "open") check(error is OperationCanceledException && state.getBoolean("cancelled"))
                else check(error is IOException && state.getBoolean("writerOpen")) {
                    "Reader must exit while the remote writer is still open: $error"
                }
                row.put("cancelToActualExitNanos", System.nanoTime() - start).put("outcome", error.javaClass.name)
                    .put("writerStillOpen", state.getBoolean("writerOpen")).put("workerExited", true).put("providerUid", state.getInt("uid"))
                    .put("boundary", "One platform contract sample, not a performance comparison or complete share-action verification")
                row.put("passed", true)
                results.put(row)
            } catch (error: Throwable) { failure = error; row.put("error", error.stackTraceToString()); throw error }
            finally {
                var cleanupFailure: Throwable? = null
                fun attempt(block: () -> Unit) { try { block() } catch (error: Throwable) {
                    if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error)
                } }
                attempt { token.cancelled = true }
                attempt { owner.close() }
                // Release only the exact nonce we reserved. This also unblocks failed test setup.
                if (reserved) attempt { resolver.call(endpoint, "release", nonce, null) }
                attempt { reader.getAndSet(null)?.close() }
                cleanups.poll()?.let { work -> attempt { cleanup.submit(Runnable { work() }).get(5, TimeUnit.SECONDS) } }
                attempt { cleanupResult?.get(5, TimeUnit.SECONDS) }
                attempt { worker?.join(3000); check(worker?.isAlive != true) { "Owned source thread did not exit" } }
                cleanup.shutdown()
                attempt { check(cleanup.awaitTermination(5, TimeUnit.SECONDS)) }
                attempt {
                    val exited = workerThreads.awaitExited(5000)
                    row.put("cleanupWorkerThreadsExited", exited)
                    check(exited) { "Owned cancellation threads have not exited" }
                }
                row.put("cleanupCompleted", cleanupFailure == null)
                cleanupFailure?.let { row.put("passed", false).put("cleanupError", it.stackTraceToString()) }
                source.getNow(null)?.let { row.put("sourceTerminal", it.stackTraceToString()) }
                File(directory, "share-cancellation-$mode.json").writeText(row.toString(2))
                cleanupFailure?.let { if (failure != null) failure!!.addSuppressed(it) else throw it }
            }
        }
        return results
    }
}
