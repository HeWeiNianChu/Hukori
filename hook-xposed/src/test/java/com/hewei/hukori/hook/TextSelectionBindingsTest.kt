package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class TextSelectionBindingsTest {
    private fun word(text: String, caret: Int) = TextSelectionBindings.wordAt(text,caret,Locale.ROOT).let { text.substring(it) }
    @Test fun selectionUsesTheCaretAndPreservesUnicodeBoundaries() {
        assertEquals("world",word("hello world",7))
        assertEquals("world",word("hello world",11))
        assertEquals("😀",word("a😀b",2))
        assertEquals("a\u0301",word("a\u0301 b",1))
        assertEquals(" ",word("ab cd",2))
    }
    @Test fun missingTextAndInvalidCaretFail() {
        assertThrows(IllegalArgumentException::class.java) { word("",0) }
        assertThrows(IllegalArgumentException::class.java) { word("a",2) }
    }
}
