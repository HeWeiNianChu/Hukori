package com.hewei.hukori.model

/** Prepared for one resolved query; rows share its parsed predicates and compiled patterns. */
class GlobalClipboardMatcher(
    private val query: GlobalClipboardQuery,
    mode: TextMatchMode = TextMatchMode.CONTAINS,
    combination: MatchCombination = MatchCombination.ANY,
    private val pinned: Boolean? = null,
) {
    private val patterns = query.text.lines().filter(String::isNotBlank)
    private val expressions = if (mode == TextMatchMode.REGEX_FULL || mode == TextMatchMode.REGEX_CONTAINS)
        patterns.associateWith { Regex(it) } else emptyMap()
    private val mode = mode
    private val combination = combination
    val needsText: Boolean get() = patterns.isNotEmpty()
    val indexedPatterns: List<String>? get() = patterns.takeIf {
        it.isNotEmpty() && mode in setOf(TextMatchMode.EXACT, TextMatchMode.CONTAINS)
    }
    val matchAll: Boolean get() = combination == MatchCombination.ALL
    val matchExactly: Boolean get() = mode == TextMatchMode.EXACT

    init {
        require(patterns.size <= 64 && patterns.all { it.length <= 2048 })
    }

    fun metadataMatches(entry: GlobalClipboardEntry): Boolean {
        if (query.scope == GlobalClipboardScope.PINNED && !entry.pinned) return false
        if (query.scope == GlobalClipboardScope.UNPINNED && entry.pinned) return false
        if (pinned != null && entry.pinned != pinned) return false
        if (query.kinds.isNotEmpty() && entry.kind !in query.kinds) return false
        if (query.updatedAfter != null && entry.updatedAt < query.updatedAfter) return false
        if (query.updatedBefore != null && entry.updatedAt > query.updatedBefore) return false
        if (query.sourcePackages.isNotEmpty()) {
            val source = entry.sourcePackage in query.sourcePackages
            val foreground = entry.foregroundPackage in query.sourcePackages
            if (!when (query.sourceField) {
                    GlobalClipboardSourceField.SOURCE -> source
                    GlobalClipboardSourceField.FOREGROUND -> foreground
                    GlobalClipboardSourceField.EITHER -> source || foreground
                }) return false
        }
        return true
    }

    fun matches(entry: GlobalClipboardEntry): Boolean {
        if (!metadataMatches(entry)) return false
        if (!needsText) return true
        check(entry.text.length == entry.charCount) { "clipboard_body_required" }
        fun matches(pattern: String): Boolean = when (mode) {
            TextMatchMode.EXACT -> entry.text == pattern
            TextMatchMode.CONTAINS -> entry.text.contains(pattern)
            TextMatchMode.REGEX_FULL -> expressions.getValue(pattern).matches(entry.text)
            TextMatchMode.REGEX_CONTAINS -> expressions.getValue(pattern).containsMatchIn(entry.text)
        }
        return if (combination == MatchCombination.ALL) patterns.all(::matches) else patterns.any(::matches)
    }
}
