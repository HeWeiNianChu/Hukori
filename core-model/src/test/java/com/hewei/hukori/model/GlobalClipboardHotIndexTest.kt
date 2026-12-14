package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test

class GlobalClipboardHotIndexTest {
    private fun entry(seq: Long, pinned: Boolean = false, text: String = "text $seq") =
        GlobalClipboardEntry(id = "entry-$seq", seq = seq, kind = GlobalClipboardEntryKind.TEXT, text = text,
            createdAt = seq, pinned = pinned, pinnedAt = if (pinned) seq else 0)

    @Test fun snapshotsHaveStableOrderAndOneBasedNegativeIndexes() {
        val index = GlobalClipboardHotIndex()
        index.publish(sequenceOf(entry(1, true), entry(2), entry(3, true)), 7, 3, 2)
        val before = index.snapshot()
        assertEquals(listOf("entry-3", "entry-1", "entry-2"), before.all.map { it.id })
        assertEquals("entry-2", before.at(-1)?.id)
        assertEquals("entry-1", before.at(-1, GlobalClipboardScope.CHRONO)?.id)
        assertNull(before.at(4))
        assertThrows(IllegalArgumentException::class.java) { before.at(0) }
        index.clear()
        assertEquals(3, before.totalCount)
        assertEquals(0, index.snapshot().totalCount)
        assertThrows(UnsupportedOperationException::class.java) { (before.all as MutableList).clear() }
    }

    @Test fun longBodiesAndBudgetOverflowAreExplicitAndCountsRemainAuthoritative() {
        val index = GlobalClipboardHotIndex()
        index.publish((1L..2000L).asSequence().map { entry(it, text = "x".repeat(10000)) }, 1, 2000, 0)
        val snapshot = index.snapshot()
        assertTrue(snapshot.estimatedBytes <= GlobalClipboardLimits.HOT_BYTES)
        assertTrue(snapshot.all.all { it.text.length <= GlobalClipboardLimits.HOT_TEXT_CHARS && !it.bodyComplete })
        assertFalse(snapshot.complete)
        assertEquals(2000, snapshot.totalCount)
        assertEquals("entry-2000", snapshot.at(1)?.id)
        assertThrows(IllegalStateException::class.java) { snapshot.at(1500) }
    }

    @Test fun shortHistoryStillKeepsOnlyRecentFiveHundredEntries() {
        val index = GlobalClipboardHotIndex()
        index.publish((1L..2000L).asSequence().map { entry(it) }, 1, 2000, 0)
        val snapshot = index.snapshot()
        assertFalse(snapshot.complete)
        assertEquals(500, snapshot.all.size)
        assertEquals("entry-2000", snapshot.chronological.first().id)
        assertEquals("entry-1501", snapshot.chronological.last().id)
        assertEquals(2000, snapshot.totalCount)
    }

    @Test fun hashesNormalizeLineEndingsButPreserveContentBoundaries() {
        fun hash(text: String, html: String? = null) = GlobalClipboardEntry.hash(GlobalClipboardEntryKind.TEXT, text, html, null, emptyList())
        assertEquals(hash("a\nb"), hash("a\r\nb"))
        assertNotEquals(hash("ab", "c"), hash("a", "bc"))
        assertNotEquals(hash("a", null), hash("a", ""))
        assertEquals("a b", GlobalClipboardEntry.previewOf("a\n\nb"))
        assertEquals(240, GlobalClipboardEntry.previewOf("x".repeat(1000)).length)
    }

    @Test fun editsDropStaleHtmlAndSettingsRejectUnboundedInput() {
        val html = entry(1).copy(kind = GlobalClipboardEntryKind.HTML, htmlText = "<b>old</b>")
        val edited = html.withText("new", 2)
        assertNull(edited.htmlText)
        assertEquals(GlobalClipboardEntryKind.TEXT, edited.kind)
        assertEquals(1, edited.copyCount)
        assertThrows(IllegalArgumentException::class.java) { GlobalClipboardSettings(retentionLimit = 999999) }
        assertThrows(IllegalArgumentException::class.java) { GlobalClipboardSettings(pinnedLimit = 101) }
    }

    @Test fun partialSnapshotNeverShiftsIndexesAcrossAnUncachedBodyOrOldPinnedRow() {
        val index = GlobalClipboardHotIndex()
        index.publish(sequenceOf(entry(3, text = "x".repeat(2000)), entry(2), entry(1)), 1, 3, 0, byteBudget = 700)
        assertTrue(index.snapshot().all.isEmpty())
        assertFalse(index.snapshot().coversIndex(1))
        index.publish((1L..2000L).asSequence().map { entry(it, pinned = it == 1L) }, 1, 2000, 1)
        val state = index.snapshot()
        assertFalse(state.coversIndex(1))
        assertFalse(state.coversIndex(1, GlobalClipboardScope.PINNED))
        assertEquals("entry-2000", state.at(1, GlobalClipboardScope.CHRONO)?.id)
        assertEquals("entry-1501", state.at(500, GlobalClipboardScope.UNPINNED)?.id)
        assertFalse(state.coversIndex(501, GlobalClipboardScope.CHRONO))
        assertFalse(state.coversIndex(-1, GlobalClipboardScope.CHRONO))
        assertNull(state.at(2001))
        assertNull(state.at(Int.MIN_VALUE))
    }
}
