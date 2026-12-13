package com.hewei.hukori.network

import com.hewei.hukori.model.HukoriDownloadSegment
import org.junit.Assert.*
import org.junit.Test

class HukoriDownloadRangesTest {
    @Test fun hugeDeclaredLengthsNeverOverflowOrOverlap() {
        for (total in listOf(Long.MAX_VALUE, Long.MAX_VALUE - 1, Long.MAX_VALUE / 2 + 1)) {
            for (connections in 1..8) {
                val segments = HukoriDownloadEngine.splitSegments(total, connections)
                assertTrue(HukoriDownloadEngine.validSegments(segments, total))
                assertEquals(total, segments.sumOf { it.end - it.start + 1 })
                assertEquals(connections, segments.size)
            }
        }
    }

    @Test fun smallResourcesNeverProduceEmptySegments() {
        val segments = HukoriDownloadEngine.splitSegments(3, 8)
        assertEquals(listOf(HukoriDownloadSegment(0, 0), HukoriDownloadSegment(1, 1), HukoriDownloadSegment(2, 2)), segments)
        assertTrue(HukoriDownloadEngine.validSegments(segments, 3))
    }

    @Test fun emptyAndUnknownLengthKeepTheirDistinctContracts() {
        assertTrue(HukoriDownloadEngine.splitSegments(0, 4).isEmpty())
        assertEquals(listOf(HukoriDownloadSegment(0, -1)), HukoriDownloadEngine.splitSegments(-1, 4))
        assertThrows(IllegalArgumentException::class.java) { HukoriDownloadEngine.splitSegments(-2, 4) }
    }
}
