package com.hewei.hukori.ui

import com.hewei.hukori.model.ResultSection
import org.junit.Assert.*
import org.junit.Test

class ResultDocumentTest {
    @Test fun clipboardRetainsWhitespaceCrLfBlankLinesAndFinalNewline() {
        val original = "  中文\r\n\r\n\tlast\n"
        val document = ResultDocument(listOf(ResultSection("返回值", original)))
        assertEquals(original, document.text)
        assertEquals(3, document.lineCount)
        assertEquals("  中文", document.line(0))
        assertEquals("", document.line(1))
        assertEquals("\r\n", document.copyLines(1, 1))
        assertEquals(original, document.copyLines(2, 0))
    }
    @Test fun adjacentSectionsHaveNoHeadersInClipboard() {
        val document = ResultDocument(listOf(ResultSection("stdout", "a\n"), ResultSection("stderr", "b")))
        assertEquals("a\n\nb", document.text)
        assertEquals("stderr", document.headings[2])
        assertEquals("b", document.copyLines(2, 2))
        assertEquals("", ResultDocument(emptyList()).copyLines(0, 0))
    }
    @Test fun durationDoesNotRoundFastExecutionDownToZeroMilliseconds() {
        assertEquals("—", formatExecutionDuration(null))
        assertEquals("400 ns", formatExecutionDuration(400))
        assertEquals("12.345 µs", formatExecutionDuration(12_345))
        assertEquals("1.234 ms", formatExecutionDuration(1_234_000))
        assertEquals("1.234 s", formatExecutionDuration(1_234_000_000))
    }

    @Test fun blocksTrackSectionRangesAndNodeStartLines() {
        val document = ResultDocument(
            listOf(
                ResultSection("日志", "line1\nline2", nodeId = "n1", kind = "log"),
                ResultSection("out", "value", nodeId = "n2", kind = "output"),
                ResultSection("错误", "boom", nodeId = "n2", kind = "error"),
            ),
        )
        assertEquals(3, document.blocks.size)
        assertEquals(0, document.startLineForNode("n1"))
        assertEquals(2, document.startLineForNode("n2"))
        assertEquals("error", document.blocks.last().kind)
        assertEquals(3, document.blocks.last().startLine)
    }
}
