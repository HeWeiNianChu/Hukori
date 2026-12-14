package com.hewei.hukori.model

import java.util.Collections
import java.util.LinkedHashMap

/** Only the history writer accesses this interface. Implementations keep rule storage independent. */
interface GlobalClipboardPersistence : AutoCloseable {
    fun load(id: String): GlobalClipboardEntry?
    fun listing(id: String): GlobalClipboardEntry? = load(id)?.listing()
    fun imageMetadata(id: String): GlobalClipboardEntry? = load(id)?.copy(text = "", htmlText = null, items = emptyList(), bodyComplete = false)
    fun visit(consumer: (GlobalClipboardEntry) -> Unit)
    fun settings(): GlobalClipboardSettings
    fun generation(): Long
    fun sequence(): Long
    /** Optional disk index. Null means the implementation does not supply candidate filtering. */
    fun textCandidates(patterns: List<String>, all: Boolean, exact: Boolean): Set<String>? = null
    fun commit(upserts: Collection<GlobalClipboardEntry>, deleted: Set<String>, settings: GlobalClipboardSettings,
        generation: Long, sequence: Long)
}

/** Serialized writer state. Full bodies live on disk or in a bounded, not-yet-durable overlay. */
class GlobalClipboardHistory(private val persistence: GlobalClipboardPersistence) : AutoCloseable {
    data class Added(val entry: GlobalClipboardEntry, val deduplicated: Boolean, val totalCount: Int)
    val index = GlobalClipboardHotIndex()
    var settings = persistence.settings()
        private set
    var generation = persistence.generation()
        private set
    private var sequence = persistence.sequence()
    private val metadata = LinkedHashMap<String, GlobalClipboardEntry>()
    private val hashes = HashMap<String, LinkedHashSet<String>>()
    private val duplicateIds = HashMap<String, String>()
    private val hotUpdates = LinkedHashMap<String, GlobalClipboardEntry>()
    private var hotUpdateBytes = 0
    private var metadataBytes = 0
    val retainedCacheBytes: Int get() = metadataBytes + pendingBytes + index.snapshot().estimatedBytes
    private val pending = LinkedHashMap<String, GlobalClipboardEntry>()
    private val deleted = LinkedHashSet<String>()
    private var pendingBytes = 0
    private var dirtySettings = false
    private var closed = false
    var imageRevision = 0L
        private set
    val dirty: Boolean get() = pending.isNotEmpty() || deleted.isNotEmpty() || dirtySettings
    val size: Int get() = metadata.size
    val pinnedCount: Int get() = metadata.values.count { it.pinned }

    init {
        persistence.visit { entry ->
            require(entry.bodyComplete) { "clipboard_incomplete_row" }
            require(metadata.put(entry.id, summary(entry)) == null) { "clipboard_duplicate_id" }
            metadataBytes += metadataCost(entry)
            hashes.getOrPut(entry.contentHash, ::LinkedHashSet).add(entry.id)
            duplicateIds[entry.contentHash] = entry.id
            sequence = maxOf(sequence, entry.seq, entry.revision)
            cache(entry)
        }
        require(size <= 5100 && pinnedCount <= settings.pinnedLimit) { "clipboard_capacity_invalid" }
        publish()
    }

    private fun checkOpen() = check(!closed) { "clipboard_closed" }
    // Cold rows retain only identity, ordering, quotas and hash bookkeeping. Display
    // metadata and bodies are loaded from SQLite; they cannot grow the resident cache.
    private fun summary(entry: GlobalClipboardEntry) = entry.copy(text = "", preview = "", htmlText = null,
        uri = null, label = "", sourcePackage = "", foregroundPackage = "", sourceAppName = "", foregroundAppName = "",
        items = emptyList(), mimeTypes = emptyList(), images = emptyList(), bodyComplete = false)

    private fun metadataCost(entry: GlobalClipboardEntry) = 512 + 2 * (entry.id.length + entry.contentHash.length)

    private fun hotEntry(entry: GlobalClipboardEntry): GlobalClipboardEntry {
        val body = entry.text.take(GlobalClipboardLimits.HOT_TEXT_CHARS)
        return entry.copy(text = body, htmlText = null, items = emptyList(),
            bodyComplete = entry.bodyComplete && body.length == entry.text.length && entry.htmlText == null && entry.items.isEmpty())
    }

    private fun cache(entry: GlobalClipboardEntry) {
        hotUpdates.remove(entry.id)?.let { hotUpdateBytes -= pendingCost(it) }
        val cached = hotEntry(entry)
        hotUpdates[entry.id] = cached
        hotUpdateBytes += pendingCost(cached)
        // Startup streams all rows; keep only a bounded recent candidate set. Publishing
        // here would expose half of a mutation under the previous generation.
        while (hotUpdates.size > GlobalClipboardLimits.HOT_ENTRIES || hotUpdateBytes > GlobalClipboardLimits.HOT_BYTES - metadataBytes - pendingBytes) {
            val oldest = hotUpdates.values.minWithOrNull(compareBy<GlobalClipboardEntry> { it.updatedAt }.thenBy { it.seq }) ?: break
            hotUpdates.remove(oldest.id)
            hotUpdateBytes -= pendingCost(oldest)
        }
    }

    private fun publish() {
        val previous = index.snapshot().byId
        // Refill evicted/deleted rows from the authoritative store only on the writer.
        // The published snapshot may have had a smaller budget while writes were pending.
        val candidates = metadata.values.sortedWith(compareByDescending<GlobalClipboardEntry> { it.updatedAt }.thenByDescending { it.seq })
            .take(GlobalClipboardLimits.HOT_ENTRIES).asSequence().map { row ->
                pending[row.id] ?: hotUpdates[row.id]
                    ?: previous[row.id]?.takeIf { it.revision == row.revision }
                    ?: hotEntry(requireNotNull(persistence.load(row.id)) { "clipboard_body_missing" })
            }
        index.publish(candidates, generation, size, pinnedCount,
            (GlobalClipboardLimits.HOT_BYTES - metadataBytes - pendingBytes).coerceAtLeast(0))
        hotUpdates.clear()
        hotUpdateBytes = 0
    }

    private fun listing(id: String): GlobalClipboardEntry = pending[id]?.listing()
        ?: index.snapshot().byId[id]?.listing() ?: persistence.listing(id) ?: error("clipboard_body_missing")

    fun get(id: String): GlobalClipboardEntry? {
        checkOpen()
        if (id !in metadata) return null
        return pending[id] ?: persistence.load(id) ?: error("clipboard_body_missing")
    }

    fun rows(scope: GlobalClipboardScope = GlobalClipboardScope.DEFAULT): List<GlobalClipboardEntry> {
        checkOpen()
        val rows = metadata.values.filter { when (scope) {
            GlobalClipboardScope.PINNED -> it.pinned
            GlobalClipboardScope.UNPINNED -> !it.pinned
            else -> true
        } }
        return when (scope) {
            GlobalClipboardScope.DEFAULT -> rows.sortedWith(compareByDescending<GlobalClipboardEntry> { it.pinned }
                .thenByDescending { if (it.pinned) it.pinnedAt else it.updatedAt }.thenByDescending { it.seq })
            GlobalClipboardScope.PINNED -> rows.sortedWith(compareByDescending<GlobalClipboardEntry> { it.pinnedAt }.thenByDescending { it.seq })
            else -> rows.sortedWith(compareByDescending<GlobalClipboardEntry> { it.updatedAt }.thenByDescending { it.seq })
        }
    }

    fun at(index: Int, scope: GlobalClipboardScope = GlobalClipboardScope.DEFAULT): GlobalClipboardEntry? {
        require(index != 0) { "序号从 1 开始" }
        val order = rows(scope)
        return order.getOrNull(if (index > 0) index - 1 else order.size + index)?.let { get(it.id) }
    }

    fun search(matcher: GlobalClipboardMatcher, scope: GlobalClipboardScope, recent: Int = 0): Sequence<GlobalClipboardEntry> {
        val candidates = rows(scope).let { if (recent > 0) it.take(recent) else it }
        val indexed = matcher.indexedPatterns?.takeIf { size > 500 }?.let { patterns ->
            persistence.textCandidates(patterns, matcher.matchAll, matcher.matchExactly)?.plus(pending.keys)
        }
        return candidates.asSequence().filter { indexed == null || it.id in indexed }.mapNotNull { row ->
            if (!matcher.needsText) return@mapNotNull listing(row.id)
            // The writer may hold an unflushed revision. Never match a prefix as the full body.
            pending[row.id]?.let { return@mapNotNull it }
            val cached = index.snapshot().byId[row.id]
            if (cached != null && cached.bodyComplete && cached.revision == row.revision) return@mapNotNull cached
            if (!matcher.metadataMatches(listing(row.id))) return@mapNotNull null
            requireNotNull(get(row.id))
        }.filter(matcher::matches)
    }

    private fun remember(entry: GlobalClipboardEntry) {
        require(entry.bodyComplete) { "clipboard_body_required" }
        val existing = metadata[entry.id]
        if (existing != null && existing.contentHash != entry.contentHash) forgetHash(existing)
        // Flush before extending the overlay; never move an unbounded queue into the heap.
        val cost = pendingCost(entry)
        if (pendingBytes + cost > GlobalClipboardLimits.HOT_BYTES - metadataBytes - metadataCost(entry)) flush()
        pending.remove(entry.id)?.let { pendingBytes -= pendingCost(it) }
        pending[entry.id] = entry
        pendingBytes += cost
        deleted.remove(entry.id)
        if ((existing?.imageBytes ?: 0L) != 0L || entry.images.isNotEmpty()) imageRevision++
        metadataBytes += metadataCost(entry) - (existing?.let(::metadataCost) ?: 0)
        metadata[entry.id] = summary(entry)
        hashes.getOrPut(entry.contentHash, ::LinkedHashSet).add(entry.id)
        duplicateIds[entry.contentHash] = entry.id
        cache(entry)
    }

    private fun forgetHash(entry: GlobalClipboardEntry) {
        hashes[entry.contentHash]?.let { ids ->
            ids.remove(entry.id)
            if (ids.isEmpty()) {
                hashes.remove(entry.contentHash)
                duplicateIds.remove(entry.contentHash)
            } else if (duplicateIds[entry.contentHash] == entry.id) {
                duplicateIds[entry.contentHash] = ids.maxBy { metadata.getValue(it).seq }
            }
        }
    }

    private fun remove(id: String): Boolean {
        val row = metadata.remove(id) ?: return false
        metadataBytes -= metadataCost(row)
        if (row.imageBytes > 0) imageRevision++
        forgetHash(row)
        pending.remove(id)?.let { pendingBytes -= pendingCost(it) }
        deleted.add(id)
        hotUpdates.remove(id)?.let { hotUpdateBytes -= pendingCost(it) }
        return true
    }

    private fun changed() { generation++; publish() }
    private fun nextSequence(): Long { check(sequence < Long.MAX_VALUE); return ++sequence }
    private fun duplicate(hash: String, excluding: String? = null): GlobalClipboardEntry? {
        val id = duplicateIds[hash] ?: return null
        return (if (id != excluding) id else hashes[hash]?.firstOrNull { it != excluding })?.let(::get)
    }

    /** Decide eviction before changing state. Shared image files are charged exactly once. */
    private fun imageEvictions(rows: Collection<GlobalClipboardEntry>, limit: Long): List<String> {
        val references = HashMap<String, Int>()
        val sizes = HashMap<String, Long>()
        rows.forEach { row -> row.images.distinctBy { it.name }.forEach { image ->
            references[image.name] = (references[image.name] ?: 0) + 1
            check(sizes.put(image.name, image.bytes)?.let { it == image.bytes } != false)
        } }
        var total = sizes.values.sum()
        val evicted = ArrayList<String>()
        rows.asSequence().filter { !it.pinned && it.images.isNotEmpty() }
            .sortedWith(compareBy<GlobalClipboardEntry> { it.updatedAt }.thenBy { it.seq }).forEach { row ->
                if (total > limit) {
                    evicted.add(row.id)
                    row.images.distinctBy { it.name }.forEach { image ->
                        val count = references.getValue(image.name) - 1
                        references[image.name] = count
                        if (count == 0) total -= sizes.getValue(image.name)
                    }
                }
            }
        require(total <= limit) { "置顶图片已达缓存上限" }
        return evicted
    }

    private fun imageRows(): List<GlobalClipboardEntry> = metadata.values.asSequence()
        .filter { it.imageBytes > 0 }.map { row ->
            pending[row.id] ?: requireNotNull(persistence.imageMetadata(row.id))
        }.toList()

    fun imageNames(): Set<String> = imageRows().flatMap { it.images }.mapTo(HashSet()) { it.name }

    private fun pendingCost(row: GlobalClipboardEntry) = row.payloadBytes() + 1024 +
        2 * (row.preview.length + row.label.length + row.sourcePackage.length + row.foregroundPackage.length +
            row.sourceAppName.length + row.foregroundAppName.length + row.mimeTypes.sumOf(String::length)) +
        row.images.sumOf { 128 + 2 * (it.name.length + it.mimeType.length) } + row.items.size * 64

    private fun prepareMutation(row: GlobalClipboardEntry) {
        if (pendingBytes + pendingCost(row) > GlobalClipboardLimits.HOT_BYTES - metadataBytes - metadataCost(row)) flush()
    }
    private fun countSum(a: Int, b: Int) = (a.toLong() + b).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

    fun add(entry: GlobalClipboardEntry, deduplicate: Boolean = settings.automaticDeduplication): Added {
        checkOpen()
        val duplicate = if (deduplicate) duplicate(entry.contentHash) else null
        val pinned = entry.pinned || duplicate?.pinned == true
        require(!pinned || duplicate?.pinned == true || pinnedCount < settings.pinnedLimit) { "置顶条目已达上限" }
        val version = nextSequence()
        val row = if (duplicate == null) entry.copy(seq = version, revision = version, pinnedAt = if (pinned) entry.updatedAt else 0)
        else duplicate.copy(revision = version, seq = if (settings.duplicateMovesToTop) version else duplicate.seq,
            updatedAt = if (settings.duplicateMovesToTop) entry.updatedAt else duplicate.updatedAt,
            pinned = pinned, pinnedAt = if (pinned && settings.duplicateMovesToTop) entry.updatedAt else duplicate.pinnedAt,
            copyCount = countSum(duplicate.copyCount, 1), sourcePackage = entry.sourcePackage,
            sourceAppName = entry.sourceAppName, foregroundPackage = entry.foregroundPackage,
            foregroundAppName = entry.foregroundAppName, sensitive = entry.sensitive)
        require(duplicate != null || row.id !in metadata) { "clipboard_id_exists" }
        val evicted = if (row.images.isEmpty()) emptyList() else
            imageEvictions(imageRows().filter { it.id != row.id } + row, settings.imageCacheBytes)
        require(row.id !in evicted) { "图片缓存空间不足" }
        prepareMutation(row)
        remember(row)
        evicted.forEach(::remove)
        trim()
        changed()
        return Added(row, duplicate != null, size)
    }

    /** Applying an existing entry preserves its original source and content identity. */
    fun copied(id: String, at: Long): GlobalClipboardEntry? {
        val old = get(id) ?: return null
        val version = nextSequence()
        val row = old.copy(revision = version,
            seq = if (settings.duplicateMovesToTop) version else old.seq,
            updatedAt = if (settings.duplicateMovesToTop) at else old.updatedAt,
            pinnedAt = if (old.pinned && settings.duplicateMovesToTop) at else old.pinnedAt,
            copyCount = countSum(old.copyCount, 1),
        )
        prepareMutation(row)
        remember(row)
        changed()
        return row
    }

    fun edit(id: String, text: String, at: Long, deduplicate: Boolean = settings.automaticDeduplication,
        label: String? = null, pinned: Boolean? = null, expectedRevision: Long = -1): GlobalClipboardEntry? {
        checkOpen()
        val old = get(id) ?: return null
        check(expectedRevision < 0 || expectedRevision == old.revision) { "条目已变化，请重新打开后编辑" }
        val body = if (text == old.text) old else old.withText(text, at)
        var edited = body.copy(updatedAt = at, label = label ?: old.label, pinned = pinned ?: old.pinned)
        val collision = if (deduplicate && edited.contentHash != old.contentHash) duplicate(edited.contentHash, id) else null
        if (collision != null) {
            edited = edited.copy(pinned = edited.pinned || collision.pinned,
                pinnedAt = maxOf(old.pinnedAt, collision.pinnedAt),
                createdAt = minOf(old.createdAt, collision.createdAt),
                copyCount = countSum(old.copyCount, collision.copyCount))
        }
        val remainingPins = pinnedCount - (if (old.pinned) 1 else 0) - (if (collision?.pinned == true) 1 else 0)
        require(!edited.pinned || remainingPins < settings.pinnedLimit) { "置顶条目已达上限" }
        val version = nextSequence()
        edited = edited.copy(seq = version, revision = version, pinnedAt = when {
            !edited.pinned -> 0
            edited.pinnedAt == 0L -> at
            else -> edited.pinnedAt
        })
        // All preconditions and any required flush precede changes to live metadata.
        prepareMutation(edited)
        if (collision != null) remove(collision.id)
        remember(edited)
        trim()
        changed()
        return edited
    }

    fun pin(id: String, pinned: Boolean, at: Long): GlobalClipboardEntry? {
        val row = get(id) ?: return null
        if (row.pinned == pinned) return row
        require(!pinned || pinnedCount < settings.pinnedLimit) { "置顶条目已达上限" }
        val version = nextSequence()
        val next = row.copy(pinned = pinned, pinnedAt = if (pinned) at else 0, seq = version, revision = version)
        prepareMutation(next)
        remember(next)
        trim()
        changed()
        return next
    }

    fun delete(ids: Collection<String>, protectPinned: Boolean = true): Int {
        checkOpen()
        val count = ids.distinct().count { id ->
            val row = metadata[id]
            row != null && (!protectPinned || !row.pinned) && remove(id)
        }
        if (count > 0) changed()
        return count
    }

    fun deduplicate(keepPinnedFirst: Boolean): Int {
        checkOpen()
        val updates = LinkedHashMap<String, GlobalClipboardEntry>()
        val removed = LinkedHashSet<String>()
        hashes.values.filter { it.size > 1 }.forEach { ids ->
            val group = ids.map { metadata.getValue(it) }
            val winner = group.maxWith(compareBy<GlobalClipboardEntry> { keepPinnedFirst && it.pinned }
                .thenBy { it.updatedAt }.thenBy { it.seq })
            updates[winner.id] = winner.copy(revision = nextSequence(), pinned = group.any { it.pinned },
                pinnedAt = group.maxOf { it.pinnedAt }, createdAt = group.minOf { it.createdAt },
                copyCount = group.fold(0) { count, entry -> countSum(count, entry.copyCount) })
            removed.addAll(ids.filter { it != winner.id })
        }
        if (removed.isEmpty()) return 0
        // Persist the previous overlay first. The actual merge is one transaction;
        // a failed read/commit cannot remove a loser from the live index.
        flush()
        val rows = object : AbstractCollection<GlobalClipboardEntry>() {
            override val size get() = updates.size
            override fun iterator(): Iterator<GlobalClipboardEntry> = updates.values.asSequence().map { summary ->
                val body = requireNotNull(persistence.load(summary.id)) { "clipboard_body_missing" }
                body.copy(revision = summary.revision, pinned = summary.pinned, pinnedAt = summary.pinnedAt,
                    createdAt = summary.createdAt, copyCount = summary.copyCount)
            }.iterator()
        }
        persistence.commit(rows, removed, settings, generation + 1, sequence)
        removed.forEach(::remove)
        deleted.removeAll(removed)
        updates.forEach { (id, row) -> metadata[id] = row }
        rows(GlobalClipboardScope.CHRONO).take(GlobalClipboardLimits.HOT_ENTRIES).forEach { row ->
            if (row.id in updates) {
                val body = requireNotNull(get(row.id))
                cache(body)
            }
        }
        changed()
        return removed.size
    }

    private fun trim() {
        rows(GlobalClipboardScope.UNPINNED).drop(settings.retentionLimit).forEach { remove(it.id) }
    }

    fun configure(next: GlobalClipboardSettings) {
        checkOpen()
        require(pinnedCount <= next.pinnedLimit) { "当前置顶数量超过新配额" }
        val evicted = imageEvictions(imageRows(), next.imageCacheBytes)
        settings = next
        evicted.forEach(::remove)
        dirtySettings = true
        trim()
        changed()
    }

    fun flush() {
        checkOpen()
        if (!dirty) return
        persistence.commit(pending.values, deleted, settings, generation, sequence)
        pending.clear()
        deleted.clear()
        pendingBytes = 0
        dirtySettings = false
        publish()
    }

    override fun close() {
        if (closed) return
        flush()
        persistence.close()
        closed = true
        metadata.clear(); hashes.clear(); duplicateIds.clear(); hotUpdates.clear(); pending.clear(); deleted.clear()
        metadataBytes = 0; pendingBytes = 0; hotUpdateBytes = 0
        index.clear()
    }
}
