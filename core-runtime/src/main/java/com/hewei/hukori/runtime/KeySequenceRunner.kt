package com.hewei.hukori.runtime

import java.util.ArrayDeque
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException

/** All methods and timer deliveries run on one domain lane. Timers are finite input events. */
class KeySequenceRunner(
    private val send: (code: Int, phase: String, downTime: Long) -> Boolean,
    private val now: () -> Long,
    private val after: (Long, () -> Unit) -> AutoCloseable,
    private val dispatch: (() -> Unit) -> Unit,
    private val longPressMs: Long = 500,
) : AutoCloseable {
    private val queue = ArrayDeque<Job>()
    @Volatile private var active: Job? = null
    private var closed = false
    @Volatile private var releaseFailure: Throwable? = null
    val idle get() = active == null && releaseFailure == null
    fun submit(code: Int, press: String, holdMs: Long, gapMs: Long, checkToken: () -> Unit): ControlPending {
        check(!closed && releaseFailure == null) { "上一按键尚未确认释放" }; require(queue.size < 32) { "按键队列已满" }
        val job = Job(code, press, holdMs, gapMs, checkToken)
        queue.addLast(job); advance()
        return ControlPending(job.future) { dispatch { cancel(job) } }
    }
    private fun advance() {
        if(active != null || queue.isEmpty() || closed || releaseFailure != null) return
        active = queue.removeFirst(); active!!.down()
    }
    private inner class Job(val code: Int, val press: String, val hold: Long, val gap: Long, val checkToken: () -> Unit) {
        val future = CompletableFuture<Any?>()
        var downTime = 0L
        var held = false
        var count = 0
        var timer: AutoCloseable? = null
        fun step(block: () -> Unit) {
            if(future.isDone || active !== this) return
            try { checkToken(); block() } catch(t: Throwable) { finish(t) }
        }
        fun schedule(delay: Long, block: () -> Unit) {
            timer = after(delay) { dispatch { timer = null; step(block) } }
        }
        fun down() = step {
            downTime = now(); held = true
            check(send(code, "DOWN", downTime)) { "系统拒绝按键按下" }
            if(press == "LONG") schedule(minOf(hold, longPressMs)) {
                check(send(code, "LONG", downTime)) { "系统拒绝长按" }
                schedule(maxOf(0, hold - longPressMs)) { up() }
            } else up()
        }
        fun up() {
            check(send(code, "UP", downTime)) { "系统拒绝按键释放" }; held = false; count++
            if(press == "DOUBLE" && count == 1) schedule(gap) { down() } else finish(null)
        }
        fun finish(original: Throwable?) {
            if(future.isDone && !held) return
            var failure = original
            try { timer?.close(); timer = null } catch(t: Throwable) { if(failure == null) failure = t else failure.addSuppressed(t) }
            if(held) {
                try { check(send(code, "UP", downTime)) { "系统拒绝取消时释放按键" }; held = false }
                catch(t: Throwable) { if(failure == null) failure = t else failure.addSuppressed(t) }
            }
            if(held) {
                releaseFailure = failure ?: IllegalStateException("按键释放状态未知")
                val pending = queue.toList(); queue.clear()
                pending.forEach { it.future.completeExceptionally(releaseFailure!!) }
            } else {
                if(active === this) { active = null; releaseFailure = null } else queue.remove(this)
            }
            if(failure == null) future.complete(mapOf("status" to "SUBMITTED", "keyCode" to code, "press" to press)) else future.completeExceptionally(failure)
            advance()
        }
    }
    private fun cancel(job: Job) = job.finish(CancellationException("按键已取消"))
    override fun close() {
        closed = true
        queue.toList().forEach(::cancel); active?.let(::cancel)
        releaseFailure?.let { throw it }
    }
}
