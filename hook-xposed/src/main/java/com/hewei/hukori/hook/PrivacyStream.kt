package com.hewei.hukori.hook

import com.hewei.hukori.runtime.OccurrenceQueue
import java.util.concurrent.atomic.AtomicLong

/** Owns delivery epochs and faults. Source callers serialize baseline/capture under the AppOps lock. */
internal class PrivacyStream(
    profile: Int, private val revision: () -> Long, private val user: () -> Int,
    private val emit: (PrivacyObservations.Edge, Long, Long) -> Unit,
    private val report: (String?) -> Unit, val stats: Stats = Stats(),
    capacity: Int = 256, private val postForTest: (((() -> Unit)) -> Boolean)? = null,
    operations: Map<Int, String>? = null,
    private val acceptsUser: (Int) -> Boolean = { it == user() },
) : AutoCloseable {
    class Stats {
        val received = AtomicLong(); val stale = AtomicLong(); val overflow = AtomicLong(); val failed = AtomicLong()
        fun values() = mapOf("隐私采集已接收" to received.get(), "过期隐私事件" to stale.get(),
            "隐私采集队列溢出" to overflow.get(), "隐私采集失败" to failed.get())
    }
    data class Token(val generation: Long, val revision: Long, val user: Int)
    private val model = PrivacyObservations(profile, operations = operations)
    private val queue = if (postForTest == null) OccurrenceQueue<() -> Unit>(capacity) { it() } else null
    @Volatile private var generation = 0L
    @Volatile private var token: Token? = null
    @Volatile private var ready = false
    @Volatile private var healthy = true
    @Volatile private var closed = false
    private fun current(t: Token) = !closed && token?.generation == t.generation && generation == t.generation && user() == t.user
    fun capture(): Token? = token?.takeIf { ready && healthy && current(it) }?.copy(revision = revision())
    fun owns(t: Token) = ready && healthy && current(t)
    val needsBaseline get() = !closed && capture() == null
    fun beginBaseline(): Token {
        check(!closed)
        ready = false
        return Token(++generation, revision(), user()).also { token = it }
    }
    fun seed(t: Token, rows: List<PrivacyObservations.Snapshot>) {
        if (!current(t)) return
        healthy = true
        val accepted = submit(t) { model.seed(rows); if (healthy && current(t)) report(null) }
        ready = accepted && healthy && current(t)
    }
    fun accept(t: Token, row: PrivacyObservations.Snapshot, nanos: Long) {
        if (!healthy || !current(t)) { stats.stale.incrementAndGet(); return }
        submit(t) {
            model.update(row)?.let { edge ->
                if (healthy && current(t) && acceptsUser(edge.uid / 100000)) emit(edge, nanos, t.revision)
            }
        }
    }
    private fun submit(t: Token, work: () -> Unit): Boolean {
        val action = {
            if (!healthy || !current(t)) { stats.stale.incrementAndGet(); Unit }
            else try { work() } catch (e: Throwable) { fail("隐私使用状态更新失败：${e.javaClass.simpleName}") }
        }
        val accepted = postForTest?.invoke(action) ?: queue!!.offer(action)
        if (accepted) stats.received.incrementAndGet()
        else { stats.overflow.incrementAndGet(); fail("隐私使用采集队列已满，有事件未送达") }
        return accepted
    }
    fun fail(message: String) {
        stats.failed.incrementAndGet(); healthy = false; ready = false
        report("$message；请重新加载规则建立基线")
    }
    fun disable() { ready = false; closed = true; generation++ }
    override fun close() {
        disable(); queue?.close()
        check(queue?.awaitClosed(2000) != false) { "隐私事件线程尚未退出" }
        model.clear(); token = null
    }
}
