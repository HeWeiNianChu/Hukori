package com.hewei.hukori.store

import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

data class SavedRuleState(val automatic: Boolean, val enabled: Boolean)
data class SavedRuleSnapshot(val states: Map<String, SavedRuleState?>, val revision: Long, val failure: Throwable? = null)

/** Serializes registration/seed with durable commits, not with a later materialized-view update.
 * Callbacks must only copy/enqueue the bounded snapshot; they never evaluate user code here. */
internal class SavedRuleStates {
    // Subscription identity must not depend on a callable reference's mutable receiver.
    private class Listener(val ids: Set<String>, val callback: (SavedRuleSnapshot) -> Unit)
    private val listeners = LinkedHashSet<Listener>()
    private var revision = 0L
    private var closed = false
    @Synchronized fun <T> committed(block: () -> T): T { check(!closed); return block() }
    @Synchronized fun subscribe(ids: Set<String>, read: (String) -> SavedRuleState?, callback: (SavedRuleSnapshot) -> Unit): AutoCloseable {
        check(!closed)
        require(ids.isNotEmpty() && ids.size <= 512 && listeners.size < 2048) { "rule_state_subscription_budget" }
        val listener = Listener(ids.toSet(), callback)
        listeners += listener
        try { callback(SavedRuleSnapshot(ids.associateWith(read), revision)) }
        catch (t: Throwable) { listeners -= listener; throw t }
        val ended = AtomicBoolean()
        return AutoCloseable { if (ended.compareAndSet(false, true)) synchronized(this) { listeners -= listener } }
    }
    @Synchronized fun publish(values: Map<String, SavedRuleState?>) {
        if (values.isEmpty()) return
        val version = ++revision
        listeners.forEach { listener ->
            val relevant = values.filterKeys { it in listener.ids }
            if (relevant.isNotEmpty()) runCatching { listener.callback(SavedRuleSnapshot(relevant, version)) }
        }
    }
    @Synchronized fun invalidate(close: Boolean = false) {
        closed = closed || close
        val failure = CancellationException("自动指令存储已退出或恢复")
        val current = listeners.toList(); listeners.clear()
        current.forEach { runCatching { it.callback(SavedRuleSnapshot(emptyMap(), ++revision, failure)) } }
    }
}
