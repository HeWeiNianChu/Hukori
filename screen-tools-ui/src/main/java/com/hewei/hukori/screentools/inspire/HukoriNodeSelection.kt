package com.hewei.hukori.screentools.inspire

import com.hewei.hukori.model.ScreenNode
import com.hewei.hukori.model.ScreenRect
import com.hewei.hukori.model.ScreenSnapshot
import com.hewei.hukori.model.ScreenToolWorkerProtocol

/** Adapts GestureEVO's selection rules to detached Hukori nodes, never AccessibilityService. */
internal class HukoriNodeSelection(snapshot: ScreenSnapshot) {
    private val nodes = snapshot.nodes
    private val parents: List<Int?>
    private val protected: BooleanArray
    private val entries: List<AccessibilityTextEntry>

    init {
        require(nodes.size <= 10_000) { "节点快照超过预算" }
        val indices = HashMap<String, Int>()
        nodes.forEachIndexed { i, n -> require(indices.put(n.key, i) == null) { "节点身份重复" } }
        parents = nodes.mapIndexed { i, n ->
            n.parentId?.let { indices["${n.windowId}:${n.windowGeneration}:$it"] }?.also {
                require(it < i) { "节点快照层次顺序无效" }
            }
        }
        protected = BooleanArray(nodes.size)
        val passwordSubtree = BooleanArray(nodes.size)
        nodes.forEachIndexed { i, n ->
            passwordSubtree[i] = n.password || parents[i]?.let { passwordSubtree[it] } == true
            if (passwordSubtree[i]) protected[i] = true
            if (n.password) {
                var parent = parents[i]
                while (parent != null) { protected[parent] = true; parent = parents[parent] }
            }
        }
        entries = nodes.mapIndexed { i, n ->
            val text = n.text?.takeIf { it.isNotEmpty() } ?: accessibilityNodeText(n.text, n.contentDescription,
                n.className, n.clickable, n.longClickable, n.checkable, n.scrollable, n.editable || n.selectionStart >= 0)
            AccessibilityTextEntry(parents[i], text, readable(n) && !protected[i])
        }
    }

    private fun readable(n: ScreenNode): Boolean = n.visible && n.boundsInScreen?.let { it.width > 0 && it.height > 0 } == true
    private fun intersects(n: ScreenNode, rect: ScreenRect): Boolean =
        n.boundsInScreen?.intersects(rect) == true && (n.visibleRegions.isEmpty() || n.visibleRegions.any { it.intersects(rect) })
    private fun ScreenRect.contains(r: ScreenRect) = left <= r.left && top <= r.top && right >= r.right && bottom >= r.bottom

    /** Named URL spans survive duplicate-text suppression; protected subtrees never do. */
    fun linkNodes(): List<Pair<ScreenNode, String>> {
        val named = nodes.indices.filter { !protected[it] && entries[it].readable && "hukoriToolLinks" in nodes[it].extras }
        return (preferredAccessibilityTextIndices(entries) + named).distinct().mapNotNull { index ->
            entries[index].text?.takeIf { entries[index].readable && !protected[index] }?.let { nodes[index] to it }
        }
    }

    /** Tiny taps pick the smallest visible node; thin drags union the touched text/image nodes. */
    fun resolve(rect: ScreenRect, threshold: Float): ScreenRect? {
        val narrow = rect.width < threshold
        val short = rect.height < threshold
        if (!narrow && !short) return rect
        val probe = rect.copy(right = maxOf(rect.right, rect.left + 1), bottom = maxOf(rect.bottom, rect.top + 1))
        val candidates = nodes.withIndex().filter { (i, n) ->
            readable(n) && intersects(n, probe) && ((narrow && short) || entries[i].text != null || accessibilityImageClass(n.className))
        }.map { requireNotNull(it.value.boundsInScreen) }
        if (narrow && short) return candidates.minByOrNull { it.width.toLong() * it.height }
        return candidates.takeIf { it.isNotEmpty() }?.reduce { a, b ->
            ScreenRect(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
        }
    }

    fun text(rect: ScreenRect): String {
        require(nodes.none { it.password && intersects(it, rect) }) { "所选区域包含密码内容" }
        val intersecting = HashSet<Int>()
        val contained = HashSet<Int>()
        nodes.forEachIndexed { i, n ->
            val bounds = n.boundsInScreen ?: return@forEachIndexed
            if (entries[i].text != null) {
                val substantial = !n.text.isNullOrEmpty() ||
                    (hasSubstantialAccessibilityOverlap(rect.left, rect.right, bounds.left, bounds.right) &&
                        hasSubstantialAccessibilityOverlap(rect.top, rect.bottom, bounds.top, bounds.bottom))
                if (intersects(n, rect) && substantial) intersecting.add(i)
                if (rect.contains(bounds)) contained.add(i)
            }
        }
        val fragments = selectedAccessibilityTextIndices(entries, intersecting, contained).mapNotNull { i ->
            val node = nodes[i]
            val value = requireNotNull(entries[i].text)
            val bounds = requireNotNull(node.boundsInScreen)
            val characters = node.characterBounds
            val selected = if (!node.text.isNullOrEmpty() && characters?.size == value.length) {
                var offset = 0
                var previous = false
                buildString {
                    // Character locations are UTF-16 offsets; a partially hit emoji must stay whole.
                    for (unit in HukoriTextCharacters.split(value)) {
                        val hit = (offset until offset + unit.length).any { characters[it]?.intersects(rect) == true }
                        if (hit || previous && unit.all { it == '\n' || it == '\r' }) append(unit)
                        if (unit.any { it != '\n' && it != '\r' }) previous = hit
                        offset += unit.length
                    }
                }
            } else value
            selected.takeIf { it.isNotEmpty() }?.let { AccessibilityTextFragment(it, bounds.top, bounds.bottom) }
        }
        return joinAccessibilityTextInReadingOrder(fragments).also {
            require(it.length <= ScreenToolWorkerProtocol.MAX_TEXT_UNITS) { "所选节点文字超过预算，请缩小选区" }
        }
    }
}
