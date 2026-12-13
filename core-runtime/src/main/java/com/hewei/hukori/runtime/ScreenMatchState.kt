package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/**
 * A partial observation is evidence of the nodes it contains, not evidence that every other node
 * disappeared. Keep its latest positive observation separate from the bounded, uncertain history.
 * In particular, history must not become the change baseline for two alternating partial pages.
 */
internal class ScreenMatchState(private val maxNodes: Int) {
    private data class Content(val text: String?, val description: String?, val hint: String?, val state: String?)
    private fun ScreenNode.content() = Content(text, contentDescription, hintText, stateDescription)
    private data class Known(val windowId: Int, val generation: Long, val content: Content, val bytes: Long)
    private val known = LinkedHashMap<String, Known>()
    private var knownBytes = 0L
    private val parents = LinkedHashMap<String, String?>()
    private var observed = emptyMap<String, Content>()
    private var present = false
    var previous: List<ScreenNode> = emptyList(); private set

    fun reset() {
        known.clear(); knownBytes = 0; parents.clear(); observed = emptyMap(); present = false; previous = emptyList()
    }

    fun apply(match: ScreenMatch, authoritative: Boolean = match.snapshot.complete): ScreenOccurrence? {
        val snapshot = match.snapshot
        val current = match.nodes.associateBy { it.key }
        val contents = current.mapValues { it.value.content() }
        val removed = if(authoritative) known.keys - current.keys else confirmedRemovals(snapshot, current.keys)
        // Use the previous positive observation for removals. Old uncertain nodes being cleaned up
        // by a complete result are convergence, not a second change of the same observed page.
        val changed = if(authoritative) {
            contents.any { (key, value) -> known[key]?.content != value } ||
                observed.any { (key, value) -> contents[key] != value }
        } else {
            contents.any { (key, value) -> observed[key] != value } || removed.any { it in observed }
        }
        removed.forEach { known.remove(it)?.let { old -> knownBytes -= old.bytes } }
        if(removed.isNotEmpty()) observed = observed - removed
        rememberParents(snapshot)
        if(!match.known) return null // Unknown absence never rearms APPEARED or emits DISAPPEARED.
        val occurrence = when {
            match.matched && !present -> ScreenOccurrence.APPEARED
            !match.matched && present -> ScreenOccurrence.DISAPPEARED
            match.matched && changed -> ScreenOccurrence.CHANGED
            else -> null
        }
        present = match.matched
        if(authoritative) { known.clear(); knownBytes = 0 }
        current.forEach { (key, node) ->
            known.remove(key)?.let { knownBytes -= it.bytes }
            val content = contents.getValue(key)
            val bytes = 256L + 2L * (key.length.toLong() + listOf(content.text, content.description, content.hint, content.state).sumOf { it?.length?.toLong() ?: 0L })
            known[key] = Known(node.windowId, node.windowGeneration, content, bytes); knownBytes += bytes
        }
        while(known.size > maxNodes || knownBytes > ScreenContentBudget.MAX_RETAINED_BYTES) {
            knownBytes -= known.remove(known.keys.first())!!.bytes
        }
        // An unchanged subset cannot shrink the baseline. A new positive observation can replace
        // it without asserting global absence. Complete results restore authoritative membership.
        if(authoritative || changed || observed.isEmpty()) {
            observed = contents
            previous = match.nodes
        }
        return occurrence
    }

    private fun confirmedRemovals(snapshot: ScreenSnapshot, matches: Set<String>): Set<String> {
        if(snapshot.source == "EVENT_TEXT") return emptySet()
        val current = snapshot.nodes.associateBy { it.key }
        val windows = snapshot.windows.associateBy { it.id }
        val detached = HashMap<String, Boolean>()
        val children = HashMap<String, Set<String>>()
        fun isDetached(key: String): Boolean {
            val path = ArrayList<String>()
            val seen = HashSet<String>()
            var child = key
            var result = false
            while(seen.add(child)) {
                val cached = detached[child]
                if(cached != null) { result = cached; break }
                path += child
                val parent = parents[child] ?: break
                val node = current[parent]
                if(node != null) {
                    result = child !in children.getOrPut(parent) { node.childIds.mapTo(HashSet()) { "${node.windowId}:${node.windowGeneration}:$it" } }
                    break
                }
                child = parent
            }
            path.forEach { detached[it] = result }
            return result
        }
        return known.filter { (key, old) ->
            key !in matches && (key in current ||
                windows[old.windowId]?.let { it.generation != old.generation } == true || isDetached(key))
        }.keys
    }

    private fun rememberParents(snapshot: ScreenSnapshot) {
        if(snapshot.source == "EVENT_TEXT") return
        if(snapshot.complete) parents.clear()
        snapshot.nodes.forEach { node ->
            parents.remove(node.key)
            parents[node.key] = node.parentId?.let { "${node.windowId}:${node.windowGeneration}:$it" }
        }
        while(parents.size > maxNodes) parents.remove(parents.keys.first())
    }

}
