package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class ClipboardHistoryRuntimeTest {
    private fun entry(text: String) = GlobalClipboardEntry(seq = 1,
        kind = GlobalClipboardEntryKind.TEXT, text = text, createdAt = 1)

    private fun plan(provider: String, vararg fields: Pair<String, String>) =
        SystemControlPlan(provider, "test", fields.toMap())
    private fun snapshot(vararg entries: GlobalClipboardEntry, total: Int = entries.size): GlobalClipboardSnapshot {
        val index = GlobalClipboardHotIndex()
        index.publish(entries.asSequence(), 1, total, entries.count { it.pinned })
        return index.snapshot()
    }

    @Test fun incompleteCoverageUsesSlowPathWhileUnfilteredCountRemainsExact() {
        val state = snapshot(entry("first"), total = 2000)
        assertNull(ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.CONTAINS, "text" to "missing"), state, 10))
        assertEquals(true, ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.COUNT_MATCH,
            "compare" to "EQ", "count" to "2000"), state, 10))
    }

    @Test fun existenceIgnoresDormantRegexAndMissingIndexIsFalse() {
        val state = snapshot(entry("value"))
        assertEquals(true, ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.ITEM_MATCH,
            "expectation" to "EXISTS", "textMode" to "REGEX_FULL", "text" to "different"), state, 10))
        assertEquals(false, ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.ITEM_MATCH,
            "expectation" to "EXISTS", "index" to "2"), state, 10))
        assertEquals(true, ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.ITEM_MATCH,
            "expectation" to "NOT_EXISTS", "index" to "2"), state, 10))
    }

    @Test fun sourceAndTimeFiltersCombineWithoutTreatingForegroundAsWriter() {
        val state = snapshot(entry("value").copy(sourcePackage = "writer.app", foregroundPackage = "reader.app", updatedAt = 9500))
        val source = plan(GlobalClipboardCapabilities.SOURCE_MATCH, "packages" to "reader.app", "matchField" to "SOURCE")
        assertEquals(false, ClipboardHistoryRuntime.fast(source, state, 10000))
        assertEquals(true, ClipboardHistoryRuntime.fast(source.copy(values = source.values + ("matchField" to "EITHER")), state, 10000))
        assertEquals(true, ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.CONTAINS,
            "packages" to "reader.app", "time" to "RECENT", "timeUnit" to "SECONDS", "age" to "1"), state, 10000))
        assertEquals(false, ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.CONTAINS,
            "time" to "OLDER", "timeUnit" to "SECONDS", "age" to "1"), state, 10000))
    }

    @Test fun readBudgetIncludesEscapingAndRepeatedFirstEntry() {
        val small = entry("content")
        val output = ClipboardHistoryRuntime.readResult(listOf(small), 5, 1)
        assertEquals("content", output["text"])
        assertEquals(1, output["count"])
        assertEquals(5, output["totalCount"])
        val escaped = entry("\u0001".repeat(40000))
        assertTrue(escaped.payloadBytes() < GlobalClipboardLimits.RESULT_BYTES)
        assertThrows(IllegalArgumentException::class.java) {
            ClipboardHistoryRuntime.readResult(listOf(escaped), 1, 0)
        }
    }

    @Test fun partialHistoryKeepsExactCachedItemAndRecentSearchOnTheFastPath() {
        val state = snapshot(entry("value").copy(sourcePackage = "writer.app"), total = 2000)
        assertEquals(true, ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.ITEM_MATCH,
            "index" to "1", "text" to "value"), state, 10))
        assertEquals(true, ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.SOURCE_MATCH,
            "target" to "LATEST", "packages" to "writer.app"), state, 10))
        assertEquals(true, ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.CONTAINS,
            "text" to "value", "recentCount" to "1"), state, 10))
        assertNull(ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.ITEM_MATCH,
            "index" to "2"), state, 10))
        assertNull(ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.CONTAINS,
            "text" to "absent", "recentCount" to "2"), state, 10))
        assertEquals(true, ClipboardHistoryRuntime.fast(plan(GlobalClipboardCapabilities.ITEM_MATCH,
            "index" to "2001", "expectation" to "NOT_EXISTS"), state, 10))
    }
}
