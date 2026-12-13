package com.hewei.hukori.model

import kotlinx.serialization.Serializable

@Serializable data class ResultSection(val label: String, val text: String, val nodeId: String = "", val kind: String = "output")
@Serializable data class ExecutionDetail(val sections: List<ResultSection> = emptyList(), val truncated: Boolean = false)
/** UTF-16 cursor into the serialized detail, with a bounded JSON response. */
@Serializable data class ExecutionOutputPage(val data: String = "", val nextOffset: Int? = null, val available: Boolean = false)

fun Language.displayName(): String = when (this) { Language.JS -> "Javascript"; Language.MVEL -> "Mvel"; Language.SHELL -> "Shell" }

/** Do not cut a surrogate pair; 4096 UTF-16 units fit under 32 KiB even with JSON escaping. */
fun outputPage(encoded: String?, offset: Int): ExecutionOutputPage {
    require(offset >= 0)
    if (encoded == null) return ExecutionOutputPage()
    require(offset <= encoded.length)
    var end = (offset + 4096).coerceAtMost(encoded.length)
    if (end < encoded.length && end > offset && encoded[end - 1].isHighSurrogate() && encoded[end].isLowSurrogate()) end--
    return ExecutionOutputPage(encoded.substring(offset, end), end.takeIf { it < encoded.length }, true)
}
