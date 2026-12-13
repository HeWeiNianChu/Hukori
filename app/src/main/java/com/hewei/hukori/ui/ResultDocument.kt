package com.hewei.hukori.ui

import com.hewei.hukori.model.ResultSection
import java.util.Locale

internal data class ResultDocumentBlock(
    val label: String,
    val kind: String,
    val nodeId: String,
    val startLine: Int,
    val endLine: Int,
    val text: String,
)

/** Offsets, not rendered/ellipsized strings, are the clipboard source of truth. */
internal class ResultDocument(sections: List<ResultSection>) {
    private val nonEmpty = sections.filter { it.text.isNotEmpty() }
    val text = nonEmpty.joinToString("\n") { it.text }
    private val starts: IntArray = buildList {
        if (text.isNotEmpty()) add(0)
        text.forEachIndexed { index, ch -> if (ch == '\n' && index + 1 < text.length) add(index + 1) }
    }.toIntArray()
    val lineCount get() = starts.size
    val blocks: List<ResultDocumentBlock> = buildList {
        var offset = 0
        nonEmpty.forEach { section ->
            val startRow = starts.binarySearch(offset).let { index -> if (index >= 0) index else (-index - 2).coerceAtLeast(0) }
            val endOffset = (offset + section.text.length - 1).coerceAtLeast(offset)
            val endRow = starts.binarySearch(endOffset).let { index -> if (index >= 0) index else (-index - 2).coerceAtLeast(startRow) }
            add(ResultDocumentBlock(section.label, section.kind, section.nodeId, startRow, endRow, section.text))
            offset += section.text.length + 1
        }
    }
    val headings: Map<Int, String> = blocks.associate { it.startLine to it.label }
    fun startLineForNode(nodeId: String): Int? = blocks.firstOrNull { it.nodeId == nodeId }?.startLine
    fun line(index: Int) = text.substring(starts[index], if (index + 1 < starts.size) starts[index + 1] else text.length).removeSuffix("\n").removeSuffix("\r")
    fun copyLines(first: Int, last: Int): String {
        if (starts.isEmpty()) return ""
        val left = minOf(first, last).coerceIn(starts.indices)
        val right = maxOf(first, last).coerceIn(starts.indices)
        return text.substring(starts[left], if (right + 1 < starts.size) starts[right + 1] else text.length)
    }
}
internal fun formatExecutionDuration(nanos: Long?): String = when {
    nanos == null -> "—"
    nanos < 1_000 -> "$nanos ns"
    nanos < 1_000_000 -> String.format(Locale.ROOT, "%.3f µs", nanos / 1_000.0)
    nanos < 1_000_000_000 -> String.format(Locale.ROOT, "%.3f ms", nanos / 1_000_000.0)
    else -> String.format(Locale.ROOT, "%.3f s", nanos / 1_000_000_000.0)
}
