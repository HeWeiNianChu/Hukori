package com.hewei.hukori.hook

import android.content.*
import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.*
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException

/** All mutation runs on the speech lane; Binder/connection callbacks only dispatch bounded work. */
internal class SpeechControls(private val context: Context, private val dispatch: (() -> Unit) -> Unit,
    private val after: (Long, () -> Unit) -> AutoCloseable) : InteractionAction() {
    private data class Job(val id: String, val plan: SystemControlPlan, val future: CompletableFuture<Any?>, var sent: Boolean = false, val terminal: java.util.concurrent.atomic.AtomicBoolean = java.util.concurrent.atomic.AtomicBoolean())
    private val jobs = LinkedHashMap<String, Job>()
    private var connection: ServiceConnection? = null
    private var remote: IHukoriSpeech? = null
    private var deadline: AutoCloseable? = null
    private var epoch = 0L
    private val appUid by lazy { context.packageManager.getApplicationInfo("com.hewei.hukori", 0).uid }
    @Volatile private var closed = false
    private fun callback(work: () -> Unit) {
        if(closed) return
        try { dispatch(work) } catch(t: java.util.concurrent.RejectedExecutionException) {
            android.util.Log.w("HukoriSpeech", "Late callback after lane retirement", t)
        }
    }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        check(!closed); token.check(); require(jobs.size < 32) { "朗读队列已满" }
        val job = Job(UUID.randomUUID().toString(), plan, CompletableFuture())
        jobs[job.id] = job
        try {
            if(remote != null) send(job) else if(connection == null) bind()
        } catch(t: Throwable) { failAll(t) }
        return ControlPending(job.future) { dispatch {
            if(jobs[job.id] !== job) return@dispatch
            if(job.sent) {
                try { remote?.cancel(job.id) ?: error("朗读服务已断开") }
                catch(t: Throwable) { failAll(t) }
            } else finish(job.id, CancellationException("排队朗读已取消"))
        } }
    }
    private fun bind() {
        val generation = ++epoch
        val candidate = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) { callback {
                if(generation != epoch || closed) return@callback
                deadline?.close(); deadline = null; remote = IHukoriSpeech.Stub.asInterface(binder)
                try { jobs.values.filterNot { it.sent }.toList().forEach(::send) } catch(t: Throwable) { failAll(t) }
            } }
            override fun onServiceDisconnected(name: ComponentName) { lost("语音服务进程断开") }
            override fun onBindingDied(name: ComponentName) { lost("语音服务连接失效") }
            override fun onNullBinding(name: ComponentName) { lost("语音服务不可用") }
            private fun lost(message: String) { callback { if(generation == epoch) failAll(CapabilityUnavailable(message)) } }
        }
        connection = candidate
        val intent = Intent().setComponent(ComponentName("com.hewei.hukori", "com.hewei.hukori.data.HukoriSpeechService"))
        if(!context.bindService(intent, candidate, Context.BIND_AUTO_CREATE)) error("无法连接应弦朗读服务")
        deadline = after(15000) { dispatch { if(generation == epoch && remote == null) failAll(CapabilityUnavailable("连接朗读服务超时")) } }
    }
    private fun send(job: Job) {
        val service = requireNotNull(remote)
        val expectedUid = appUid
        val generation = epoch
        job.sent = true
        service.speak(job.id, JsonObject(job.plan.values.mapValues { JsonPrimitive(it.value) }).toString(), object : IHukoriSpeechResult.Stub() {
            override fun finished(requestId: String, error: String) {
                if(Binder.getCallingUid() != expectedUid || requestId != job.id || !job.terminal.compareAndSet(false, true)) return
                val message = error.take(1024)
                callback { if(generation == epoch && jobs[requestId] === job) finish(requestId, message.takeIf(String::isNotEmpty)?.let(::IllegalStateException)) }
            }
        })
    }
    private fun finish(id: String, error: Throwable?) {
        val job = jobs.remove(id) ?: return
        var failure = error
        if(jobs.isEmpty()) try { unbind() } catch(t: Throwable) { if(failure == null) failure = t else failure.addSuppressed(t) }
        if(failure == null) job.future.complete(mapOf("status" to "COMPLETED", "utteranceId" to id, "stream" to job.plan.text("stream")))
        else job.future.completeExceptionally(failure)
    }
    private fun failAll(error: Throwable) {
        val pending = jobs.values.toList(); jobs.clear()
        try { unbind() } catch(t: Throwable) { error.addSuppressed(t) }
        pending.forEach { it.future.completeExceptionally(error) }
    }
    private fun unbind() {
        deadline?.close(); deadline = null; epoch++; remote = null
        connection?.let { context.unbindService(it); connection = null }
    }
    override fun close() { check(jobs.isEmpty()) { "朗读仍在退出" }; closed = true; unbind() }
}
