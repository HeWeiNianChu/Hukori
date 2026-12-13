package com.hewei.hukori.screentools.worker

import java.util.concurrent.locks.ReentrantLock

/** Same item mutations/deadlines are ordered; unrelated pins/exports don't share an I/O lock. */
internal object HukoriToolItemLocks {
    private class Entry { val lock = ReentrantLock(); var users = 0 }
    private val entries = HashMap<String, Entry>()
    fun <T> withItem(key: String, block: () -> T): T {
        require(key.length in 1..160)
        val entry = synchronized(entries) { entries.getOrPut(key, ::Entry).also { it.users++ } }
        entry.lock.lock()
        try { return block() }
        finally {
            entry.lock.unlock()
            synchronized(entries) { if (--entry.users == 0) entries.remove(key, entry) }
        }
    }
    internal val retainedKeys get() = synchronized(entries) { entries.size }
}
