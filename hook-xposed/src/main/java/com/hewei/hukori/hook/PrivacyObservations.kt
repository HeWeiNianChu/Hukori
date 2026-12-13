package com.hewei.hukori.hook

import com.hewei.hukori.model.PrivacyUsage
import java.util.IdentityHashMap

/** Serial worker model. Raw sessions stay separate until the final per-app/category edge. */
internal class PrivacyObservations(private val profile: Int, private val capacity: Int = 8192, private val operations: Map<Int, String>? = null) {
    data class Key(val uid: Int, val packageName: String, val op: Int, val device: String, val tag: String?)
    data class Snapshot(val key: Key, val active: Boolean)
    data class Edge(val uid: Int, val packageName: String, val operation: String, val started: Boolean)
    private data class Group(val uid: Int, val packageName: String, val operation: String)
    private val active = HashSet<Key>()
    private val counts = HashMap<Group, Int>()
    fun clear() { active.clear(); counts.clear() }
    fun seed(rows: List<Snapshot>) {
        clear()
        rows.forEach { update(it) }
    }
    fun update(row: Snapshot): Edge? {
        val k = row.key
        val operation = (if (operations == null) PrivacyUsage.operation(k.op, profile) else operations[k.op]) ?: return null
        require(k.uid >= 0 && k.packageName.isNotBlank()) { "隐私使用事件缺少应用身份" }
        val group = Group(k.uid, k.packageName, operation)
        if (row.active) {
            if (k in active) return null
            check(active.size < capacity) { "隐私使用活跃记录超出容量" }
            active.add(k)
            val count = counts[group] ?: 0
            counts[group] = count + 1
            return if (count == 0) Edge(k.uid, k.packageName, operation, true) else null
        }
        if (!active.remove(k)) return null
        val count = checkNotNull(counts[group])
        if (count > 1) { counts[group] = count - 1; return null }
        counts.remove(group)
        return Edge(k.uid, k.packageName, operation, false)
    }
}

/** Collapses only nested mutations of the same attribution, never consecutive real transitions. */
internal class PrivacyTransactions {
    class Ticket internal constructor(val receiver: Any, val before: PrivacyObservations.Snapshot) {
        internal var depth = 1
    }
    private val local = ThreadLocal<IdentityHashMap<Any, Ticket>>()
    fun enter(receiver: Any, snapshot: () -> PrivacyObservations.Snapshot): Ticket {
        val map = local.get() ?: IdentityHashMap<Any, Ticket>().also(local::set)
        map[receiver]?.let { it.depth++; return it }
        try { return Ticket(receiver, snapshot()).also { map[receiver] = it } }
        catch (t: Throwable) { if (map.isEmpty()) local.remove(); throw t }
    }
    fun leave(ticket: Ticket): Boolean {
        if (--ticket.depth != 0) return false
        val map = checkNotNull(local.get())
        check(map.remove(ticket.receiver) === ticket)
        if (map.isEmpty()) local.remove()
        return true
    }
}
