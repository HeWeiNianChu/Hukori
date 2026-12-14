package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test

class GlobalClipboardHistoryTest {
    private class MemoryStore : GlobalClipboardPersistence {
        val entries = LinkedHashMap<String, GlobalClipboardEntry>()
        var config = GlobalClipboardSettings()
        var revision = 0L
        var seq = 0L
        var fail = false
        var loads = 0
        override fun load(id: String): GlobalClipboardEntry? {
            loads++
            return entries[id]
        }
        override fun visit(consumer: (GlobalClipboardEntry) -> Unit) = entries.values.forEach(consumer)
        override fun settings() = config
        override fun generation() = revision
        override fun sequence() = seq
        override fun close() {}
        override fun commit(upserts: Collection<GlobalClipboardEntry>, deleted: Set<String>, settings: GlobalClipboardSettings,
            generation: Long, sequence: Long) {
            check(!fail)
            deleted.forEach(entries::remove)
            upserts.forEach { entries[it.id] = it }
            config = settings; revision = generation; seq = sequence
        }
    }
    private fun entry(id: Int, text: String = "value $id", pinned: Boolean = false) = GlobalClipboardEntry(
        id = "entry-$id", seq = 0, kind = GlobalClipboardEntryKind.TEXT, text = text,
        createdAt = id.toLong(), mimeTypes = listOf("text/plain"), pinned = pinned, sourcePackage = "app.$id")

    @Test fun deletingHotRowsRefillsOlderRowsWithoutChangingTheirOrder() {
        val store = MemoryStore().apply { config = config.copy(retentionLimit = 1000) }
        val history = GlobalClipboardHistory(store)
        repeat(501) { history.add(entry(it)) }
        history.flush()
        assertEquals(500, history.index.snapshot().byId.size)
        assertNull(history.index.snapshot().byId["entry-0"])
        history.delete(listOf("entry-500"), false)
        val snapshot = history.index.snapshot()
        assertTrue(snapshot.complete)
        assertEquals(500, snapshot.byId.size)
        assertEquals("entry-499", snapshot.chronological.first().id)
        assertEquals("entry-0", snapshot.chronological.last().id)
        assertTrue(snapshot.byId.getValue("entry-0").bodyComplete)
        history.close()
    }

    @Test fun flushingPendingBodiesRestoresAvailableHotBudget() {
        val history = GlobalClipboardHistory(MemoryStore())
        repeat(100) { history.add(entry(it, "x".repeat(5000) + it), false) }
        val before = history.index.snapshot().byId.size
        history.flush()
        assertTrue(history.index.snapshot().byId.size >= before)
        assertTrue(history.retainedCacheBytes <= GlobalClipboardLimits.HOT_BYTES)
        assertEquals(history.generation, history.index.snapshot().generation)
        history.close()
    }

    @Test fun completeShortBodiesRemainAvailableOnTheFastIndexAfterMutations() {
        val history = GlobalClipboardHistory(MemoryStore())
        val added = history.add(entry(1)).entry
        assertTrue(history.index.snapshot().byId.getValue(added.id).bodyComplete)
        history.edit(added.id, "changed", 2)
        val snapshot = history.index.snapshot()
        assertEquals(history.generation, snapshot.generation)
        assertEquals("changed", snapshot.byId.getValue(added.id).text)
        assertTrue(snapshot.byId.getValue(added.id).bodyComplete)
        history.close()
    }

    @Test fun dedupPreservesIdentityAndPinAndTracksRealSource() {
        val history = GlobalClipboardHistory(MemoryStore())
        val original = history.add(entry(1, "same", true))
        assertEquals(1, original.totalCount)
        val duplicate = history.add(entry(2, "same"))
        assertTrue(duplicate.deduplicated)
        assertEquals(1, duplicate.totalCount)
        assertEquals("entry-1", duplicate.entry.id)
        assertTrue(duplicate.entry.pinned)
        assertEquals("app.2", duplicate.entry.sourcePackage)
        assertEquals(2, duplicate.entry.copyCount)
        assertEquals(1, history.size)
        history.close()
    }

    @Test fun applyingHistoryPreservesSourcesAndAdvancesCopyCountWithoutAddingRows() {
        val store = MemoryStore()
        val history = GlobalClipboardHistory(store)
        val original = history.add(entry(1, "same", true).copy(foregroundPackage = "foreground.app")).entry
        history.add(entry(2))
        val copied = history.copied(original.id, 10)!!
        assertEquals(original.sourcePackage, copied.sourcePackage)
        assertEquals(original.foregroundPackage, copied.foregroundPackage)
        assertEquals(original.contentHash, copied.contentHash)
        assertEquals(2, copied.copyCount)
        assertEquals(10L, copied.updatedAt)
        assertEquals(10L, copied.pinnedAt)
        assertEquals(2, history.size)
        history.flush()
        assertEquals(copied, store.load(copied.id))
        history.close()
    }

    @Test fun editCollisionPreservesEditedIdAndPinnedContent() {
        val history = GlobalClipboardHistory(MemoryStore())
        history.add(entry(1, "first"))
        history.add(entry(2, "second", true))
        val result = history.edit("entry-1", "second", 3)!!
        assertEquals("entry-1", result.id)
        assertTrue(result.pinned)
        assertEquals(2, result.copyCount)
        assertNull(history.get("entry-2"))
        assertEquals(1, history.size)
        history.close()
    }

    @Test fun staleEditorCannotOverwriteContentAndUnrelatedCapturesDoNotConflict() {
        val history = GlobalClipboardHistory(MemoryStore())
        val original = history.add(entry(1)).entry
        history.add(entry(2))
        val edited = history.edit(original.id, "changed", 3, expectedRevision = original.revision)!!
        assertEquals("changed", edited.text)
        val generation = history.generation
        assertThrows(IllegalStateException::class.java) {
            history.edit(original.id, "stale", 4, expectedRevision = original.revision)
        }
        assertEquals(generation, history.generation)
        assertEquals(edited, history.get(original.id))
        history.close()
    }

    @Test fun imageMetadataCanBeEditedWithoutLosingItsBody() {
        val history = GlobalClipboardHistory(MemoryStore())
        val image = GlobalClipboardImage("a".repeat(64), 32, 32, 100)
        val original = history.add(GlobalClipboardEntry(id = "image", seq = 0,
            kind = GlobalClipboardEntryKind.IMAGE, uri = image.name, images = listOf(image),
            mimeTypes = listOf("image/png"), createdAt = 1)).entry
        val edited = history.edit(original.id, original.text, 2, label = "photo", pinned = true,
            expectedRevision = original.revision)!!
        assertEquals(original.contentHash, edited.contentHash)
        assertEquals(original.images, edited.images)
        assertEquals(original.uri, edited.uri)
        assertEquals("photo", edited.label)
        assertTrue(edited.pinned)
        assertEquals(2L, edited.pinnedAt)
        history.close()
    }

    @Test fun retentionNeverEvictsPinnedAndDeleteCanProtectIt() {
        val history = GlobalClipboardHistory(MemoryStore())
        history.configure(GlobalClipboardSettings(retentionLimit = 200))
        history.add(entry(1, pinned = true))
        (2..205).forEach {
            val added = history.add(entry(it))
            assertEquals(minOf(it, 201), added.totalCount)
        }
        assertEquals(201, history.size)
        assertNotNull(history.get("entry-1"))
        assertNull(history.get("entry-2"))
        assertEquals(0, history.delete(listOf("entry-1")))
        assertEquals(1, history.delete(listOf("entry-1"), protectPinned = false))
        history.close()
    }

    @Test fun failedFlushRetainsOverlayAndSuccessfulReopenPreservesSequence() {
        val store = MemoryStore()
        val history = GlobalClipboardHistory(store)
        history.add(entry(1))
        store.fail = true
        assertThrows(IllegalStateException::class.java) { history.flush() }
        assertEquals("value 1", history.get("entry-1")!!.text)
        store.fail = false
        history.flush()
        val generation = history.generation
        history.close()
        val reopened = GlobalClipboardHistory(store)
        assertEquals(generation, reopened.generation)
        assertTrue(reopened.add(entry(2)).entry.seq > store.seq)
        reopened.close()
    }

    @Test fun failedDeduplicationDoesNotRemoveTheLiveDuplicate() {
        val store = MemoryStore()
        val history = GlobalClipboardHistory(store)
        history.add(entry(1, "same"), false)
        history.add(entry(2, "same", true), false)
        history.flush()
        val generation = history.generation
        store.fail = true
        assertThrows(IllegalStateException::class.java) { history.deduplicate(true) }
        assertEquals(2, history.size)
        assertEquals(generation, history.generation)
        assertNotNull(history.get("entry-1"))
        assertNotNull(history.get("entry-2"))
        store.fail = false
        assertEquals(1, history.deduplicate(true))
        assertEquals("entry-2", history.at(1)!!.id)
        assertEquals(2, history.at(1)!!.copyCount)
        history.close()
    }

    @Test fun copyingWithoutReorderingStillInvalidatesAnEditorRevision() {
        val history = GlobalClipboardHistory(MemoryStore())
        history.configure(history.settings.copy(duplicateMovesToTop = false))
        val original = history.add(entry(1)).entry
        val copied = history.copied(original.id, 10)!!
        assertEquals(original.seq, copied.seq)
        assertEquals(original.updatedAt, copied.updatedAt)
        assertTrue(copied.revision > original.revision)
        assertThrows(IllegalStateException::class.java) {
            history.edit(original.id, "stale", 11, expectedRevision = original.revision)
        }
        history.close()
    }

    @Test fun maximumHistoryBoundsCombinedCacheAndSearchesColdMetadata() {
        val store = MemoryStore()
        store.config = GlobalClipboardSettings(retentionLimit = 5000)
        repeat(5000) { index ->
            val value = entry(index + 1).copy(label = "label".repeat(50), sourceAppName = "name".repeat(64))
            store.entries[value.id] = value
        }
        val history = GlobalClipboardHistory(store)
        assertTrue(history.retainedCacheBytes <= GlobalClipboardLimits.HOT_BYTES)
        assertTrue(history.index.snapshot().all.size <= 500)
        assertFalse(history.index.snapshot().complete)
        val match = GlobalClipboardMatcher(GlobalClipboardQuery(sourcePackages = setOf("app.1")))
        assertEquals("entry-1", history.search(match, GlobalClipboardScope.DEFAULT).single().id)
        history.add(entry(5001, "a".repeat(65536)))
        assertTrue(history.retainedCacheBytes <= GlobalClipboardLimits.HOT_BYTES)
        history.close()
    }

    @Test fun fullTextSearchUsesCompleteHotBodiesAndPendingEditsWithoutReloadingThem() {
        val store = MemoryStore()
        GlobalClipboardHistory(store).use { history ->
            history.add(entry(1, "first"))
            history.add(entry(2, "second"))
            history.flush()
            val query = GlobalClipboardMatcher(GlobalClipboardQuery(text = "first"))
            store.loads = 0
            assertEquals("entry-1", history.search(query, GlobalClipboardScope.DEFAULT).single().id)
            assertEquals(0, store.loads)
            history.edit("entry-1", "edited", 3)
            store.loads = 0
            assertTrue(history.search(query, GlobalClipboardScope.DEFAULT).none())
            assertEquals(0, store.loads)
        }
    }

    @Test fun fullTextQueryFindsTextBeyondHotPrefix() {
        val history = GlobalClipboardHistory(MemoryStore())
        history.add(entry(1, "a".repeat(10000) + "needle"))
        history.flush()
        val matcher = GlobalClipboardMatcher(GlobalClipboardQuery(text = "needle"))
        val hot = history.index.snapshot().byId.getValue("entry-1")
        assertThrows(IllegalStateException::class.java) { matcher.matches(hot) }
        assertEquals(1, history.search(matcher, GlobalClipboardScope.DEFAULT).count())
        history.close()
    }

    @Test fun multiItemHashIncludesEachPayloadAndRegexKeepsStandardMatchingSemantics() {
        fun entryWithItem(value: String) = entry(1).copy(items = listOf(GlobalClipboardItem(text = value)),
            contentHash = GlobalClipboardEntry.hash(GlobalClipboardEntryKind.MIXED, "same", null, null,
                emptyList(), listOf(GlobalClipboardItem(text = value))))
        assertNotEquals(entryWithItem("a").contentHash, entryWithItem("b").contentHash)
        val matcher = GlobalClipboardMatcher(GlobalClipboardQuery(text = "(?=value)value"), TextMatchMode.REGEX_CONTAINS)
        assertTrue(matcher.matches(entry(1)))
    }
}
