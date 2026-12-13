package com.hewei.hukori.runtime

import kotlinx.serialization.json.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Only app-action failures expose partial results; the engine keeps ordinary error semantics. */
class ApplicationActionFailure(val output: Map<String, Any?>) : RuntimeException("部分应用操作失败，请查看逐目标结果")

/** Detached, per-invocation receipts. A cancelled worker can retain this object until its call returns. */
internal class ApplicationBatchReceipt(val label: String, val nodeId: String) {
    private var userId: Int? = null
    private val rows = ArrayList<Map<String, Any?>>()
    private var submitting: Map<String, Any?>? = null
    private var closed = false

    @Synchronized fun submitting(user: Int, identity: Map<String, Any?>) {
        if (closed) throw CancellationException("批量操作已结束")
        userId = user
        submitting = identity + ("userId" to user)
    }

    @Synchronized fun completed(user: Int, row: Map<String, Any?>) {
        if (closed) return
        userId = user
        rows.add(row + ("userId" to user))
        submitting = null
    }

    // The inputs have already passed the package or recent-card batch limit.
    @Synchronized fun close(keepPartial: Boolean): Map<String, Any?>? {
        if (closed) return null
        closed = true
        val result = if (keepPartial && (rows.isNotEmpty() || submitting != null)) {
            submitting?.let { rows.add(it + ("status" to "UNKNOWN")) }
            mapOf("status" to "PARTIAL", "userId" to userId, "count" to rows.size, "items" to rows.toList())
        } else null
        rows.clear()
        submitting = null
        return result
    }
}

object ApplicationActionResults {
    /** The action owns this primitive tree; never invoke arbitrary returned objects' toString. */
    fun display(value: Any?): String {
        var remaining = 32_768
        fun encode(v: Any?, depth: Int): JsonElement {
            if(--remaining < 0 || depth > 8) return JsonPrimitive("<结果超过展示预算>")
            return when(v) {
                null -> JsonNull
                is String -> JsonPrimitive(v.take(4096))
                is Boolean -> JsonPrimitive(v)
                is Int -> JsonPrimitive(v)
                is Long -> JsonPrimitive(v)
                is Map<*, *> -> JsonObject(v.entries.take(4096).associate { (key, item) ->
                    (key as? String ?: "<非文本键>") to encode(item, depth + 1)
                })
                is List<*> -> JsonArray(v.take(4096).map { encode(it, depth + 1) })
                else -> JsonPrimitive("<非应用动作数据>")
            }
        }
        return encode(value, 0).toString().take(256 * 1024 + 1)
    }

    fun finish(user: Int, items: List<Map<String, Any?>>): Map<String, Any?> {
        val failed = items.any { it["status"] in setOf("FAILED", "REJECTED", "UNKNOWN") }
        val result = mapOf("status" to if(failed) "PARTIAL_FAILURE" else if(items.isEmpty()) "NO_OP" else if(items.any { it["status"] == "SUBMITTED" }) "SUBMITTED" else "COMPLETED",
            "userId" to user, "count" to items.size, "items" to items.toList())
        if(failed) throw ApplicationActionFailure(result)
        return result
    }
}

data class ApplicationTask(val id: Int, val packageName: String, val user: Int, val display: Int)

/** Module-owned, bounded, call-driven recent-task traversal. No periodic expiry work. */
class ApplicationSwitchSessions(private val now: () -> Long, private val capacity: Int = 16) {
    private data class Session(val order: List<ApplicationTask>, val last: Int, val touched: Long)
    data class Selection(val target: ApplicationTask?, internal val order: List<ApplicationTask>, internal val user: Int, internal val display: Int, internal val generation: Long)
    private var generation = 0L
    init { require(capacity > 0) }
    private val sessions = LinkedHashMap<Pair<Int, Int>, Session>()
    @Synchronized fun choose(user: Int, display: Int, current: Int, recent: List<ApplicationTask>, previous: Boolean): Selection {
        require(recent.size <= 4096) { "最近任务超出预算" }
        val instant = now()
        sessions.entries.removeAll { instant < it.value.touched || instant - it.value.touched > 5000 }
        val valid = recent.filter { it.id >= 0 && it.user == user && it.display == display }
        val ids = valid.associateBy { it.id }
        val key = user to display
        val cached = sessions[key]?.takeIf { it.last == current }
        val order = cached?.order?.filter { ids[it.id]?.packageName == it.packageName }
            ?.takeIf { rows -> rows.any { it.id == current } }
            ?: valid.distinctBy { it.packageName }.map { row ->
                valid.firstOrNull { it.id == current && it.packageName == row.packageName } ?: row
            }
        if(order.size < 2) return Selection(null, order, user, display, generation)
        val index = order.indexOfFirst { it.id == current }
        // From launcher / an excluded surface, previous opens the newest app, next the oldest.
        val next = if(index < 0) { if(previous) 0 else order.lastIndex }
            else Math.floorMod(index + if(previous) 1 else -1, order.size)
        return Selection(order[next].takeUnless { it.id == current }, order, user, display, generation)
    }
    @Synchronized fun submitted(selection: Selection) {
        if(selection.generation != generation) return
        val target = selection.target ?: return
        val key = selection.user to selection.display
        sessions.remove(key)
        while(sessions.size >= capacity) sessions.remove(sessions.keys.first())
        sessions[key] = Session(selection.order, target.id, now())
    }
    @Synchronized fun clear() { generation++; sessions.clear() }
}

/** The alarm owns this bounded lease until the awaiting coroutine actually resumes/cancels. */
class ResumedActionResult(val value: Any?, private val release: () -> Unit) : AutoCloseable {
    private val closed = AtomicBoolean()
    override fun close() { if(closed.compareAndSet(false, true)) release() }
}

/** Registration and delivery can race; cancellation must still remove a late-installed alarm. */
class OneShotAction(private val token: RunToken, private val result: () -> Any?) {
    val future = CompletableFuture<Any?>()
    private val lock = Any()
    private var registration: AutoCloseable? = null
    private var terminal = false
    private var completed = false
    private var active = 0
    private var value: Any? = null
    private var failure: Throwable? = null
    fun attach(owned: AutoCloseable) {
        val discard = synchronized(lock) {
            check(registration == null)
            if(terminal) true else { registration = owned; false }
        }
        if(discard) owned.close()
    }
    fun deliver() {
        synchronized(lock) {
            if(terminal) return
            terminal = true; active++; registration = null // one-shot notification consumed
        }
        try {
            token.check()
            val acquired = result()
            synchronized(lock) { value = acquired }
        } catch(t: Throwable) { synchronized(lock) { if(failure == null) failure = t else failure!!.addSuppressed(t) } }
        finally { synchronized(lock) { active-- }; completeIfExited() }
    }
    fun fail(error: Throwable) {
        val owned = synchronized(lock) {
            if(completed) return
            terminal = true; active++
            if(failure == null) failure = error
            registration.also { registration = null }
        }
        try { owned?.close() } catch(t: Throwable) { synchronized(lock) { failure!!.addSuppressed(t) } }
        finally { synchronized(lock) { active-- }; completeIfExited() }
    }
    private fun completeIfExited() {
        val outcome = synchronized(lock) {
            if(!terminal || active != 0 || completed) return
            completed = true
            (value to failure).also { value = null; failure = null }
        }
        if(outcome.second == null) future.complete(outcome.first) else {
            try { (outcome.first as? ResumedActionResult)?.close() }
            catch(t: Throwable) { outcome.second!!.addSuppressed(t) }
            future.completeExceptionally(outcome.second!!)
        }
    }
    fun cancel() = fail(CancellationException("等待已取消"))
    fun pending() = ControlPending(future, ::cancel)
}
