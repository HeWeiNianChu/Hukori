package com.hewei.hukori.runtime

import com.hewei.hukori.model.SystemBar
import com.hewei.hukori.model.SystemBarMode
import com.hewei.hukori.model.SystemBarSpec

/** Module-owned intent, deliberately separate from observed visibility and node leases.
 * The platform serializes access with its window-manager lock. */
class SystemBarRequests(private val capacity: Int = 32) {
    data class Key(val user: Int, val display: Int, val bar: SystemBar)
    data class Entry(val request: SystemBarRequest, val revision: Long)
    private val entries = LinkedHashMap<Key, Entry>()
    private var sequence = 0L

    fun get(user: Int, display: Int, bar: SystemBar): Entry? = entries[Key(user, display, bar)]
    fun put(user: Int, display: Int, bar: SystemBar, mode: SystemBarMode, spec: SystemBarSpec): Entry {
        require(user >= 0 && display >= 0)
        val key = Key(user, display, bar)
        require(key in entries || entries.size < capacity) { "系统栏控制数量达到上限" }
        return Entry(SystemBarRequest(mode, spec), ++sequence).also { entries[key] = it }
    }
    fun checkCapacity(user: Int, display: Int, bar: SystemBar) {
        require(Key(user, display, bar) in entries || entries.size < capacity) { "系统栏控制数量达到上限" }
    }
    fun displays(): Set<Int> = entries.keys.mapTo(LinkedHashSet()) { it.display }
    fun removeDisplay(display: Int) { entries.keys.removeAll { it.display == display } }
    fun clear() { entries.clear(); sequence++ }
    val empty: Boolean get() = entries.isEmpty()
}
