package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.atomic.AtomicBoolean

/** Bounded occurrence registry; completion is both logical terminal AND physical retirement.
 * Callback invocations belong to the caller's delivery executor and never run under this lock.
 */
class ExternalOccurrences(private val publish: (ExternalReceipt) -> Unit, private val capacity: Int = 64) {
    private class Item(val id: String, val userId: Int) {
        val executions = LinkedHashMap<String, ExternalExecution>()
        var revision = 0L
        var sealed = false
        var error: String? = null
    }
    private val epoch = java.util.UUID.randomUUID().toString()
    fun state(userId: Int) = synchronized(lock) { ExternalOccurrenceSnapshot(epoch, active(userId)) }
    private val lock = Any()
    private val items = LinkedHashMap<String, Item>()
    private val owners = HashMap<String, String>()
    fun begin(id: String, userId: Int) = synchronized(lock) {
        require(id.length in 1..128)
        check(id !in items) { "此事件已提交" }
        check(items.size < capacity) { "等待中的外部事件过多" }
        items[id] = Item(id, userId)
    }
    fun active(userId: Int): List<String> = synchronized(lock) { items.values.filter { it.userId == userId }.map { it.id } }
    /** Register before launching so immediate rejection/retirement cannot race the receipt. */
    fun execution(id: String, ruleId: String, triggerIds: List<String>, browsers: List<String>): Ticket {
        val ticket = Ticket(id)
        synchronized(lock) {
            val item = items.getValue(id)
            check(!item.sealed)
            item.executions[ticket.key] = ExternalExecution(ticket.key, ruleId, triggerIds, browserPackages = browsers)
        }
        return ticket
    }
    inner class Ticket internal constructor(private val occurrence: String) : AutoCloseable {
        internal val key = java.util.UUID.randomUUID().toString()
        private val closed = AtomicBoolean()
        fun bind(executionId: String, record: ExecutionRecord?) {
            val receipt = synchronized(lock) {
                val item = items[occurrence] ?: return
                val old = item.executions.getValue(key)
                item.executions[key] = old.copy(id = executionId, status = if(old.status != RunStatus.RUNNING)old.status else record?.status ?: old.status)
                owners[executionId] = occurrence
                snapshot(item)
            }
            publish(receipt)
        }
        fun failed() {
            synchronized(lock) { items[occurrence]?.let { it.executions[key] = it.executions.getValue(key).copy(status = RunStatus.UNAVAILABLE) } }
            close()
        }
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val receipt = synchronized(lock) {
                val item = items[occurrence] ?: return
                item.executions[key] = item.executions.getValue(key).copy(retired = true)
                snapshot(item)
            }
            publish(receipt)
        }
    }
    fun changed(record: ExecutionRecord) {
        val receipt = synchronized(lock) {
            val item = (owners[record.id] ?: record.triggerEvent?.id)?.let(items::get) ?: return
            val key = item.executions.entries.firstOrNull { it.value.id == record.id || it.value.ruleId == record.ruleId }?.key ?: return
            owners[record.id] = item.id
            val previous = item.executions.getValue(key)
            item.executions[key] = previous.copy(id = record.id, status = if(previous.status != RunStatus.RUNNING) previous.status else record.status)
            snapshot(item)
        }
        publish(receipt)
    }
    fun seal(id: String, error: String? = null) {
        val receipt = synchronized(lock) {
            val item = items[id] ?: return
            item.sealed = true; item.error = error?.take(512)
            snapshot(item)
        }
        publish(receipt)
    }
    private fun snapshot(item: Item): ExternalReceipt {
        val runs = item.executions.values.toList()
        val complete = item.sealed && runs.all { it.retired && it.status != RunStatus.RUNNING }
        if (complete) {
            items.remove(item.id)
            runs.forEach { owners.remove(it.id) }
        }
        return ExternalReceipt(item.id, runs, complete, item.error, ++item.revision)
    }
}
