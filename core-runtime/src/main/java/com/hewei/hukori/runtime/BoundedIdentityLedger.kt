package com.hewei.hukori.runtime

import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/** Weak identity keys: never invokes equals/hashCode on a borrowed system object. */
class BoundedIdentityLedger<V>(private val capacity: Int, private val onCollected: (V) -> Unit = {}) {
    private class Key(value: Any, queue: ReferenceQueue<Any>? = null) : WeakReference<Any>(value, queue) {
        private val hash = System.identityHashCode(value)
        override fun hashCode() = hash
        override fun equals(other: Any?) = this === other || other is Key && get()?.let { it === other.get() } == true
    }
    private val collected = ReferenceQueue<Any>()
    private val values = HashMap<Key, V>()
    private fun reap() { while (true) { val key = collected.poll() ?: break; values.remove(key)?.let(onCollected) } }
    @Synchronized operator fun get(key: Any): V? { reap(); return values[Key(key)] }
    @Synchronized fun put(key: Any, value: V) {
        reap(); val identity = Key(key, collected)
        check(values.containsKey(identity) || values.size < capacity) { "identity_ledger_full" }
        values[identity] = value
    }
    @Synchronized fun remove(key: Any): V? { reap(); return values.remove(Key(key)) }
    @Synchronized fun retainValues(keep: Set<V>) { reap(); values.entries.removeAll { it.value !in keep } }
    @Synchronized fun clear() { values.clear(); reap() }
    @Synchronized fun size(): Int { reap(); return values.size }
}
