package com.hewei.hukori.store

/** Kotlin ignoreCase uses simple character folding; do not substitute locale lowercase or word FTS. */
object SearchIndex {
    fun fold(text: String): String = buildString(text.length) {
        var offset=0
        while(offset<text.length) {
            val point=Character.codePointAt(text,offset)
            appendCodePoint(Character.toLowerCase(Character.toUpperCase(point)))
            offset+=Character.charCount(point)
        }
    }
    /** Separator-insensitive folding for UI search boxes without changing store FTS folding. */
    fun normalize(text: String): String = fold(text).replace("-", "").replace("_", "")
    fun tokens(query: String): List<String> = query.trim().split(Regex("\\s+")).map(::normalize).filter(String::isNotEmpty)
    fun matches(haystack: String, query: String): Boolean {
        val terms = tokens(query)
        if (terms.isEmpty()) return true
        val folded = normalize(haystack)
        return terms.all { it in folded }
    }
    fun grams(text: String, width: Int): Set<String> {
        val s=fold(text)
        return if(s.length<width) emptySet() else (0..s.length-width).mapTo(linkedSetOf()) { s.substring(it,it+width) }
    }
    fun terms(name: String, description: String): Set<String> = (1..3).flatMapTo(linkedSetOf()) { width ->
        grams(name,width).map { "$width:${hex(it)}" } + grams(description,width).map { "$width:${hex(it)}" }
    }
    fun query(text: String): Set<String> = minOf(3,text.length).let { width ->
        if(width==0) emptySet() else grams(text,width).mapTo(linkedSetOf()) { "$width:${hex(it)}" }
    }
    // UTF-16 preserves Java/Kotlin sort order, including supplementary and unpaired code units.
    fun hex(text: String): String = buildString(text.length*4) { text.forEach { append(it.code.toString(16).padStart(4,'0')) } }
    fun signed(value: Long): String = java.lang.Long.toUnsignedString(value xor Long.MIN_VALUE,16).padStart(16,'0')
}
