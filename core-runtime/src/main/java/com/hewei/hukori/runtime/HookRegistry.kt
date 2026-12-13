package com.hewei.hukori.runtime

/** Called exclusively from the Hook configuration control thread. */
interface HookBackend<K, H, O> {
    fun install(key: K, owners: List<O>, generation: Long): H
    fun replace(handle: H, owners: List<O>, generation: Long): H
    fun remove(handle: H)
}
class HookRegistry<K, H, O>(private val backend: HookBackend<K, H, O>) {
    private val installed = LinkedHashMap<K, H>()
    private val owners = LinkedHashMap<K, List<O>>()
    val size get() = installed.size
    fun update(desired: Map<K, List<O>>, generation: Long): Map<K, Throwable> {
        val failures = LinkedHashMap<K, Throwable>()
        for (key in installed.keys.filter { it !in desired }.toList()) {
            try { backend.remove(installed.getValue(key)); installed.remove(key); owners.remove(key) }
            catch (e: Throwable) { failures[key] = e }
        }
        desired.forEach { (key, nextOwners) ->
            try {
                if (owners[key] == nextOwners) return@forEach
                val old = installed[key]
                installed[key] = if (old == null) backend.install(key, nextOwners.toList(), generation)
                    else backend.replace(old, nextOwners.toList(), generation)
                owners[key] = nextOwners.toList()
            } catch (e: Throwable) { failures[key] = e }
        }
        return failures
    }
}
