package com.hewei.hukori.runtime

import com.hewei.hukori.model.SystemControlPlan
import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException

interface SpeechDriver : AutoCloseable {
    fun speak(id: String, plan: SystemControlPlan)
    fun stop()
}

/** Serialized by the host. A failed stop poisons this owner; queued speech is never started. */
class SpeechQueue(private val create: (Long) -> Unit) : AutoCloseable {
    companion object {
        /** The speech IPC reserves an empty string for success. Every failure must stay nonempty. */
        fun failureMessage(error: Throwable?): String = error?.let {
            it.message?.takeIf(String::isNotBlank)?.take(1024) ?: "朗读失败（${it.javaClass.simpleName}）"
        }.orEmpty()
    }
    private data class Job(val id: String, val plan: SystemControlPlan, val result: CompletableFuture<Any?>)
    private val waiting = ArrayDeque<Job>()
    private var active: Job? = null
    private val cancelledDuringInit = ArrayList<Job>()
    private var driver: SpeechDriver? = null
    private val failedLateClosures = ArrayList<SpeechDriver>()
    private var preparing = false
    private var generation = 0L
    private var closed = false
    val size get() = waiting.size + cancelledDuringInit.size + if(active == null) 0 else 1
    fun enqueue(id: String, plan: SystemControlPlan): CompletableFuture<Any?> {
        check(!closed) { "语音队列已关闭，请重新执行" }; require(size < 32) { "朗读队列已满" }
        require(active?.id != id && waiting.none { it.id == id } && cancelledDuringInit.none { it.id == id }) { "朗读请求 ID 重复" }
        val result = CompletableFuture<Any?>(); waiting.addLast(Job(id, plan, result)); advance(); return result
    }
    private fun advance() {
        if(closed || active != null) return
        if(waiting.isEmpty()) { release(); return }
        if(driver == null) {
            if(!preparing) {
                preparing = true; generation++
                try { create(generation) } catch(t: Throwable) { ready(generation, null, t) }
            }
            return
        }
        active = waiting.removeFirst()
        val job = active!!
        try { driver!!.speak(job.id, job.plan) } catch(t: Throwable) {
            // A failed reply does not prove that the engine accepted no audio.
            try { driver!!.stop() } catch(stop: Throwable) { t.addSuppressed(stop); abort(t); return }
            finished(generation, job.id, t)
        }
    }
    fun ready(epoch: Long, value: SpeechDriver?, error: Throwable? = null) {
        if(epoch != generation || closed || !preparing) {
            if(value != null) try { value.close() } catch(t: Throwable) {
                if(failedLateClosures.none { it === value }) failedLateClosures += value
                abort(t)
                throw t
            }
            return
        }
        preparing = false
        if(error != null || value == null) {
            val failure = error ?: IllegalStateException("语音引擎初始化失败")
            driver = value
            try { release() } catch(t: Throwable) { failure.addSuppressed(t); abort(failure); return }
            val jobs = waiting.toList(); waiting.clear(); generation++
            jobs.forEach { it.result.completeExceptionally(failure) }
            finishInitializingCancellations()
            return
        }
        driver = value
        try { advance() } catch(t: Throwable) { abort(t) }
        finishInitializingCancellations()
    }
    fun finished(epoch: Long, id: String, error: Throwable? = null) {
        val job = active?.takeIf { epoch == generation && it.id == id } ?: return
        active = null
        var failure = error
        if(waiting.isEmpty()) try { release() } catch(t: Throwable) {
            if(failure == null) failure = t else failure.addSuppressed(t)
            abort(failure)
        }
        if(failure == null) job.result.complete(mapOf("status" to "COMPLETED", "utteranceId" to id, "stream" to job.plan.text("stream")))
        else job.result.completeExceptionally(failure)
        advance()
    }
    fun cancel(id: String) {
        val job = active?.takeIf { it.id == id }
        if(job != null) {
            val error = CancellationException("朗读已取消")
            try { driver?.stop() } catch(t: Throwable) { error.addSuppressed(t); abort(error); return }
            finished(generation, id, error)
        } else {
            val queued = waiting.firstOrNull { it.id == id } ?: return
            waiting.remove(queued)
            if(preparing && waiting.isEmpty()) cancelledDuringInit += queued
            else queued.result.completeExceptionally(CancellationException("排队朗读已取消"))
            if(active == null && waiting.isEmpty() && !preparing) try { release() } catch(t: Throwable) { abort(t) }
        }
    }
    private fun finishInitializingCancellations() {
        val jobs = cancelledDuringInit.toList(); cancelledDuringInit.clear()
        jobs.forEach { it.result.completeExceptionally(CancellationException("排队朗读已取消")) }
    }
    private fun release() {
        val value = driver ?: return
        value.close() // Retain a failed close for explicit owner cleanup.
        driver = null; generation++
    }
    private fun abort(error: Throwable) {
        closed = true; generation++
        val jobs = waiting.toList() + listOfNotNull(active) + cancelledDuringInit
        waiting.clear(); cancelledDuringInit.clear(); active = null
        try { release() } catch(t: Throwable) { if(t !== error) error.addSuppressed(t) }
        jobs.forEach { it.result.completeExceptionally(error) }
    }
    override fun close() {
        closed = true
        var failure: Throwable? = null
        try { driver?.stop() } catch(t: Throwable) { failure = t }
        val error = failure ?: CancellationException("朗读服务已关闭")
        abort(error)
        failedLateClosures.toList().forEach { value ->
            try { value.close(); failedLateClosures.remove(value) }
            catch(t: Throwable) { if(t !== error) error.addSuppressed(t) }
        }
        if(driver != null || failedLateClosures.isNotEmpty()) throw error
    }
}
