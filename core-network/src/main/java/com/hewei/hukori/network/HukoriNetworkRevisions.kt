package com.hewei.hukori.network

/** Registration's initial snapshots are not new recovery events. This also prevents an initial
 * callback from starting a retry every time the short-lived app transport is recreated. */
internal class HukoriNetworkRevisions<C, L>(initial: Map<Long, Pair<C?, L?>>) {
    private data class Entry<C, L>(var capabilities: C?, var links: L?, var revision: Long = 0)
    private val entries = initial.mapValuesTo(HashMap()) { Entry(it.value.first, it.value.second) }
    private var version = 0L
    private var closed = false
    @Synchronized fun revision(network: Long): Long = entries[network]?.revision ?: 0L
    @Synchronized fun available(network: Long): Boolean {
        if (closed || entries.containsKey(network)) return false
        entries[network] = Entry(null, null, ++version)
        return true
    }
    @Synchronized fun capabilities(network: Long, value: C): Boolean {
        if (closed) return false
        val entry = entries[network] ?: Entry<C, L>(null, null).also { entries[network] = it }
        val changed = entry.capabilities != null && entry.capabilities != value
        entry.capabilities = value
        if (changed) entry.revision = ++version
        return changed
    }
    @Synchronized fun links(network: Long, value: L): Boolean {
        if (closed) return false
        val entry = entries[network] ?: Entry<C, L>(null, null).also { entries[network] = it }
        val changed = entry.links != null && entry.links != value
        entry.links = value
        if (changed) entry.revision = ++version
        return changed
    }
    @Synchronized fun lost(network: Long): Boolean = !closed && entries.remove(network) != null
    @Synchronized fun close() { closed = true; entries.clear() }
}
