package com.hewei.hukori.validation

import android.content.Context
import android.net.Uri
import android.os.*
import com.hewei.hukori.model.ScriptNode
import com.hewei.hukori.model.ShareContent
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.runtime.RunToken
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** Production import/cancellation/release, using only this test package and its source provider. */
internal object CapabilityShareActionCancellationChecks {
    fun run(context: Context, directory: File): JSONArray {
        check(context.packageName == CapabilityBatchOwnedChecks.PACKAGE)
        val resolver = context.contentResolver
        val source = Uri.parse("content://${context.packageName}.test.blocking-share")
        val destination = Uri.parse("content://${context.packageName}.share-content")
        val type = Class.forName("com.hewei.hukori.hook.ShareContentControl", true, context.classLoader)
        val constructor = type.declaredConstructors.single { it.parameterCount == 3 }.apply { isAccessible = true }
        val execute = type.getDeclaredMethod("execute", SystemControlPlan::class.java, RunToken::class.java).apply { isAccessible = true }
        val store = File(context.cacheDir, "hukori-outgoing-shares")
        check(store.isDirectory || store.mkdirs())
        val artifactName = Regex("[0-9a-f-]{36}")
        val rows = JSONArray()
        for (mode in listOf("open", "read")) {
            val before = store.list()?.toSet() ?: error("Cannot inspect the owned share directory")
            val nonce = System.nanoTime().toString()
            val entered = CountDownLatch(1)
            val copied = CompletableFuture<String>()
            val completed = CompletableFuture<Throwable>()
            val active = AtomicBoolean(true)
            val token = RunToken()
            val cleanups = ArrayBlockingQueue<() -> Unit>(1)
            val workerThreads = CapabilityOwnedThreads()
            val cleanup = Executors.newSingleThreadExecutor(workerThreads.factory("HukoriShareActionCleanup"))
            // FileObserver callbacks only enqueue. These bounded, event-driven diagnostics do
            // not run I/O on Android's shared FileObserver callback thread and never poll files.
            val events = ThreadPoolExecutor(0, 1, 1, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(8),
                workerThreads.factory("HukoriShareCopyEvidence"))
            @Suppress("DEPRECATION")
            val observer = object : FileObserver(store.absolutePath, FileObserver.MODIFY) {
                override fun onEvent(event: Int, path: String?) {
                    if (!active.get() || copied.isDone || event and FileObserver.MODIFY == 0 || path == null ||
                        path in before || !artifactName.matches(path)) return
                    try { events.execute {
                        if (active.get() && !copied.isDone) try {
                            val file = File(store, path)
                            // A truncate notification may precede the real write. Only the
                            // notification whose one bounded read sees the source byte counts.
                            if (file.length() == 1L && file.inputStream().use { it.read() } == 42) copied.complete(path)
                        } catch (error: Throwable) { if (active.get()) copied.completeExceptionally(error) }
                    } } catch (error: Throwable) { if (active.get()) copied.completeExceptionally(error) }
                }
            }
            var reserved = false
            var worker: Thread? = null
            var cleanupResult: Future<*>? = null
            var failure: Throwable? = null
            val row = JSONObject().put("id", "production-share-action-cancellation-$mode").put("passed", false)
            try {
                val reply = requireNotNull(resolver.call(source, "reserve", nonce, Bundle().apply {
                    putString("mode", mode)
                    putParcelable("entered", CapabilityOwnedCallbacks.entered(entered))
                }))
                reserved = true
                val uri = requireNotNull(reply.getString("uri"))
                val plan = ShareContent.parse(ScriptNode(provider = ShareContent.ID,
                    configuration = mapOf("attachments" to JsonPrimitive(uri))))
                val enqueue: ((() -> Unit) -> Unit) = { check(cleanups.offer(it)) }
                val control = constructor.newInstance(context, enqueue, destination)
                if (mode == "read") observer.startWatching()
                worker = Thread({
                    try {
                        val value = execute.invoke(control, plan, token)
                        completed.complete(IllegalStateException("Cancelled import returned $value"))
                    } catch (error: Throwable) {
                        completed.complete(if (error is InvocationTargetException) error.targetException else error)
                    }
                }, "HukoriShareActionSource").apply { start() }
                check(entered.await(5, TimeUnit.SECONDS)) { "Production action never reached the owned source" }
                if (mode == "read") {
                    row.put("copiedArtifact", copied.get(5, TimeUnit.SECONDS))
                    val stack = worker.stackTrace
                    row.put("stackBeforeCancel", JSONArray(stack.map { it.toString() }))
                    check(stack.any { it.className == "libcore.io.IoBridge" && it.methodName == "read" }) {
                        "Inconclusive: one stack snapshot did not prove production import's blocked read"
                    }
                }
                val start = System.nanoTime()
                token.cancelled = true
                row.put("cancelRequestNanos", System.nanoTime() - start)
                val work = requireNotNull(cleanups.poll(1, TimeUnit.SECONDS))
                cleanupResult = cleanup.submit(Runnable { work() })
                val outcome = completed.get(5, TimeUnit.SECONDS)
                cleanupResult.get(5, TimeUnit.SECONDS)
                worker.join(3000)
                check(!worker.isAlive && cleanups.isEmpty()) { "Production import/cleanup did not exit" }
                val state = requireNotNull(resolver.call(source, "status", nonce, null))
                check(state.getInt("uid") != Process.myUid())
                if (mode == "open") check(outcome is OperationCanceledException && state.getBoolean("cancelled"))
                else check(outcome is IOException && state.getBoolean("writerOpen")) {
                    "Production reader must exit while its source writer remains open: $outcome"
                }
                val after = store.list()?.toSet() ?: error("Cannot verify the owned share cleanup")
                check(after == before) { "Cancelled import retained or removed an unexpected artifact: ${after - before} / ${before - after}" }
                row.put("cancelToActualExitNanos", System.nanoTime() - start).put("outcome", outcome.javaClass.name)
                    .put("artifactsRestored", true).put("sourceWriterStillOpen", state.getBoolean("writerOpen"))
                    .put("workerExited", true).put("providerUid", state.getInt("uid"))
                    .put("boundary", "Owned production import cancellation; no chooser submission, cross-user routing or comparative performance claim")
                    .put("passed", true)
                rows.put(row)
            } catch (error: Throwable) { failure = error; row.put("error", error.stackTraceToString()); throw error }
            finally {
                var cleanupFailure: Throwable? = null
                fun attempt(block: () -> Unit) { try { block() } catch (error: Throwable) {
                    val prior = cleanupFailure
                    if (prior == null) cleanupFailure = error else prior.addSuppressed(error)
                } }
                active.set(false)
                attempt { observer.stopWatching() }
                attempt { token.cancelled = true }
                // Releasing only this nonce also unblocks the production worker on test failure.
                if (reserved) attempt { resolver.call(source, "release", nonce, null) }
                cleanups.poll()?.let { work -> attempt { cleanup.submit(Runnable { work() }).get(5, TimeUnit.SECONDS) } }
                attempt { cleanupResult?.get(5, TimeUnit.SECONDS) }
                attempt { worker?.join(5000); check(worker?.isAlive != true) { "Production source thread has not exited" } }
                cleanup.shutdown(); events.shutdown()
                attempt { check(cleanup.awaitTermination(5, TimeUnit.SECONDS)) }
                attempt { check(events.awaitTermination(5, TimeUnit.SECONDS)) }
                attempt {
                    val exited = workerThreads.awaitExited(5000)
                    row.put("cleanupAndEvidenceWorkerThreadsExited", exited)
                    check(exited) { "Owned action cleanup/evidence threads have not exited" }
                }
                attempt { check(worker?.isAlive != true && store.list()?.toSet() == before) { "Owned import artifacts/worker were not restored" } }
                row.put("cleanupCompleted", cleanupFailure == null)
                cleanupFailure?.let { row.put("passed", false).put("cleanupError", it.stackTraceToString()) }
                File(directory, "share-action-cancellation-$mode.json").writeText(row.toString(2))
                cleanupFailure?.let { error -> val prior = failure; if (prior == null) throw error else prior.addSuppressed(error) }
            }
        }
        return rows
    }
}
