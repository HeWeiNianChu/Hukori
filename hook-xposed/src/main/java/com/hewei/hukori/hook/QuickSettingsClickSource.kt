package com.hewei.hukori.hook

import java.util.IdentityHashMap

/** Tracks original rendezvous SharedFlow deliveries. A slot is borrowed until its NEXT take
 * or successful freeSlot. Pre-existing slots also cover a take begun before Hook installation.
 * emit returning seals the source, but does not prove that a collector has returned.
 */
internal class QuickSettingsClickSource(private val changed: () -> Unit, private val capacity: Int = 64) {
    private class Delivery(val request: Any)
    private class Flow {
        val requests = IdentityHashMap<Any, MutableSet<Any>>()
        val slots = IdentityHashMap<Any, Delivery>()
        var entered = 0
        var unknown: Throwable? = null
        fun observed(slot: Any) { requests.values.forEach { it.remove(slot) } }
    }
    private val lock = Any()
    private val flows = IdentityHashMap<Any, Flow>()
    init { require(capacity > 0) }

    /** The caller captures existing slots and registers them under the original flow monitor. */
    fun add(flow: Any, request: Any, possibleSlots: List<Any> = emptyList()) = synchronized(lock) {
        require(possibleSlots.size <= capacity) { "磁贴原输入订阅超过观察容量" }
        check(flows[flow]?.requests?.containsKey(request) != true)
        flows.getOrPut(flow, ::Flow).requests[request] =
            java.util.Collections.newSetFromMap(IdentityHashMap<Any, Boolean>()).also { it.addAll(possibleSlots) }
    }
    private fun record(source: Flow, slot: Any, request: Any?) {
        // The original take reached its return boundary, so any pre-install call on this
        // same collector slot is no longer unobserved. New calls are covered by the Hook.
        source.observed(slot)
        if (request != null && source.requests.containsKey(request)) {
            if (source.slots.size >= capacity && !source.slots.containsKey(slot))
                source.unknown = IllegalStateException("磁贴原输入交付超过观察容量")
            else source.slots[slot] = Delivery(request)
        }
    }
    fun adopt(flow: Any, slot: Any, request: Any) = synchronized(lock) {
        val current = requireNotNull(flows[flow])
        check(current.requests.containsKey(request))
        record(current, slot, request)
    }
    fun quiet(flow: Any, request: Any): Boolean = synchronized(lock) {
        val source = flows[flow] ?: return@synchronized true
        source.unknown == null && source.entered == 0 && source.requests[request]?.isEmpty() != false &&
            source.slots.values.none { it.request === request }
    }
    fun failure(flow: Any): Throwable? = synchronized(lock) { flows[flow]?.unknown }
    /** Call only after actual emitter exit. [neverDelivered] must be proven before bypassing
     * pre-install uncertainty (emit never entered, or all original collectors really exited).
     */
    fun retireIfQuiet(flow: Any, request: Any, neverDelivered: Boolean = false): Boolean = synchronized(lock) {
        val source = flows[flow] ?: return@synchronized true
        if (source.unknown != null || source.entered != 0 || source.slots.values.any { it.request === request } ||
            !neverDelivered && source.requests[request]?.isEmpty() == false) return@synchronized false
        source.requests.remove(request)
        if (source.requests.isEmpty()) { check(source.slots.isEmpty()); flows.remove(flow) }
        true
    }

    /** No Chain is retained. The original call and any synchronous resumes are covered. */
    fun take(flow: Any, slot: Any, find: (Any) -> Any?, original: () -> Any?): Any? {
        val source = synchronized(lock) {
            flows[flow]?.also { it.entered++; it.slots.remove(slot) }
        }
        try {
            val answer = original()
            val request = answer?.let(find)
            synchronized(lock) { (source ?: flows[flow])?.let { record(it, slot, request) } }
            return answer
        } catch (error: Throwable) {
            synchronized(lock) { (source ?: flows[flow])?.unknown = error }
            throw error
        } finally {
            val tracked = synchronized(lock) {
                source?.let { it.entered-- }
                source != null || flows.containsKey(flow)
            }
            if (tracked) changed()
        }
    }
    fun free(flow: Any, slot: Any, original: () -> Any?): Any? {
        val (source, previous, pending) = synchronized(lock) {
            val source = flows[flow]?.also { it.entered++ }
            Triple(source, source?.slots?.get(slot), source?.requests?.values?.filter { slot in it }.orEmpty())
        }
        try {
            val answer = original()
            synchronized(lock) { (source ?: flows[flow])?.let { current ->
                // Requests admitted after this free began may already belong to a reused
                // slot. Only discharge the pre-existing uncertainty captured at entry.
                pending.forEach { it.remove(slot) }
                // freeSlot resumes emitters AFTER making this slot available for reuse. A
                // reentrant new collector can already own a different delivery on this slot.
                if (current.slots[slot] === previous) current.slots.remove(slot)
            } }
            return answer
        } catch (error: Throwable) {
            synchronized(lock) { (source ?: flows[flow])?.unknown = error }
            throw error
        } finally {
            val tracked = synchronized(lock) {
                source?.let { it.entered-- }
                source != null || flows.containsKey(flow)
            }
            if (tracked) changed()
        }
    }
    val idle: Boolean get() = synchronized(lock) { flows.isEmpty() }
}
