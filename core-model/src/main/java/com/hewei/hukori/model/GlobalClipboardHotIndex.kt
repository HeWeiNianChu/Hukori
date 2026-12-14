package com.hewei.hukori.model

import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

/** One published view for a whole condition evaluation; omitted bodies are never treated as empty. */
data class GlobalClipboardSnapshot(
    val all: List<GlobalClipboardEntry>,
    val chronological: List<GlobalClipboardEntry>,
    val pinned: List<GlobalClipboardEntry>,
    val unpinned: List<GlobalClipboardEntry>,
    val byId: Map<String, GlobalClipboardEntry>,
    val generation: Long,
    val totalCount: Int,
    val pinnedCount: Int,
    val estimatedBytes: Int,
    val complete: Boolean,
) {
    fun entries(scope: GlobalClipboardScope) = when (scope) {
        GlobalClipboardScope.DEFAULT -> all
        GlobalClipboardScope.CHRONO -> chronological
        GlobalClipboardScope.PINNED -> pinned
        GlobalClipboardScope.UNPINNED -> unpinned
    }

    fun count(scope: GlobalClipboardScope) = when (scope) {
        GlobalClipboardScope.PINNED -> pinnedCount
        GlobalClipboardScope.UNPINNED -> totalCount - pinnedCount
        else -> totalCount
    }

    /** Each cached chronological row belongs to a contiguous prefix, never a sparse sample. */
    fun coversPrefix(scope: GlobalClipboardScope, size: Int): Boolean {
        require(size >= 0)
        if (size == 0) return true
        val rows = entries(scope)
        val ordered = when (scope) {
            GlobalClipboardScope.DEFAULT, GlobalClipboardScope.PINNED -> pinned.size == pinnedCount
            else -> true
        }
        return ordered && rows.size >= minOf(size, count(scope))
    }

    fun coversIndex(index: Int, scope: GlobalClipboardScope = GlobalClipboardScope.DEFAULT): Boolean {
        require(index != 0) { "序号从 1 开始" }
        val position = if (index > 0) index.toLong() else count(scope).toLong() + index + 1
        return position <= 0 || position > count(scope) || coversPrefix(scope, position.toInt())
    }

    /** Public indexes are 1-based; negative indexes count backwards. Zero is invalid. */
    fun at(index: Int, scope: GlobalClipboardScope = GlobalClipboardScope.DEFAULT): GlobalClipboardEntry? {
        require(index != 0) { "序号从 1 开始" }
        check(coversIndex(index, scope)) { "历史索引需要完整读取" }
        val rows = entries(scope)
        val position = if (index > 0) index.toLong() - 1 else count(scope).toLong() + index
        return if (position in 0L until rows.size.toLong()) rows[position.toInt()] else null
    }
}

/** The writer streams persisted metadata. Published state never retains the full body or cursor. */
class GlobalClipboardHotIndex {
    private val current = AtomicReference(GlobalClipboardSnapshot(emptyList(), emptyList(), emptyList(), emptyList(),
        emptyMap(), 0, 0, 0, 0, true))
    fun snapshot(): GlobalClipboardSnapshot = current.get()
    fun clear() { current.set(GlobalClipboardHotIndex().snapshot()) }

    fun publish(entries: Sequence<GlobalClipboardEntry>, generation: Long, totalCount: Int, pinnedCount: Int,
        byteBudget: Int = GlobalClipboardLimits.HOT_BYTES) {
        require(totalCount in 0..5100 && pinnedCount in 0..100 && pinnedCount <= totalCount)
        var bytes = 0
        val cached = ArrayList<GlobalClipboardEntry>()
        require(byteBudget in 0..GlobalClipboardLimits.HOT_BYTES)
        val candidates = entries.sortedWith(compareByDescending<GlobalClipboardEntry> { it.updatedAt }.thenByDescending { it.seq })
            .take(GlobalClipboardLimits.HOT_ENTRIES)
        for (source in candidates) {
            val body = source.text.take(GlobalClipboardLimits.HOT_TEXT_CHARS)
            val row = source.copy(text = body, htmlText = null, items = emptyList(),
                mimeTypes = Collections.unmodifiableList(source.mimeTypes.toList()),
                images = Collections.unmodifiableList(source.images.toList()),
                bodyComplete = source.bodyComplete && body.length == source.text.length && source.htmlText == null && source.items.isEmpty())
            val cost = 512 + 2 * (row.id.length + row.contentHash.length + row.text.length + row.preview.length +
                row.label.length + (row.uri?.length ?: 0) + row.sourcePackage.length + row.foregroundPackage.length +
                row.sourceAppName.length + row.foregroundAppName.length + row.mimeTypes.sumOf(String::length)) +
                row.images.sumOf { 96 + 2 * (it.name.length + it.mimeType.length) }
            // Skipping a large row would make a cached index refer to the wrong entry.
            if (bytes + cost > byteBudget) break
            cached.add(row)
            bytes += cost
        }
        fun frozen(rows: List<GlobalClipboardEntry>) = Collections.unmodifiableList(rows)
        val chronological = frozen(cached.sortedWith(compareByDescending<GlobalClipboardEntry> { it.updatedAt }.thenByDescending { it.seq }))
        val pinned = frozen(cached.filter { it.pinned }.sortedWith(compareByDescending<GlobalClipboardEntry> { it.pinnedAt }.thenByDescending { it.seq }))
        val unpinned = frozen(chronological.filterNot { it.pinned })
        current.set(GlobalClipboardSnapshot(frozen(pinned + unpinned), chronological, pinned, unpinned,
            Collections.unmodifiableMap(cached.associateBy { it.id }), generation, totalCount, pinnedCount, bytes, cached.size == totalCount))
    }
}
