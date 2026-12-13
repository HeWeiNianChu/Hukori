package com.hewei.hukori.ui

import org.junit.Assert.*
import org.junit.Test

class EditorLocationTest {
    @Test fun acceptsSmallAndLargeLocationsWithoutLosingColumns() {
        assertEquals(1 to 1, parseEditorLocation("1", 5000))
        assertEquals(4096 to 73, parseEditorLocation(" 4096:73 ", 5000))
        assertEquals(5000 to 1, parseEditorLocation("5000", 5000))
    }
    @Test fun invalidLocationsCannotJump() {
        listOf("", "0", "-1", "5001", "1:0", "1:-1", "1:", "1:2:3", "abc", "9999999999999")
            .forEach { assertNull(it, parseEditorLocation(it, 5000)) }
    }
}
