package com.hewei.hukori.ui.editor

import org.junit.Assert.*
import org.junit.Test

class ShortcutLayoutTest {
    @Test fun savedOrderSurvivesNewActionsAndInvalidEntries() {
        val normalized = ShortcutLayout(0, 9, listOf("REDO", "SEARCH", "REDO", "obsolete"), listOf("}", "=", "obsolete")).normalized()
        assertEquals(1, normalized.actionRows)
        assertEquals(3, normalized.characterRows)
        assertEquals(listOf("REDO", "SEARCH"), normalized.actions.take(2))
        assertEquals(EditorShortcut.entries.size, normalized.actions.size)
        assertEquals(listOf("}", "="), normalized.characters.take(2))
        assertEquals(listOf("}", "=", "obsolete"), normalized.characters)
    }
    @Test fun movingAcrossRowsPreservesEveryActionExactlyOnce() {
        val order = EditorShortcut.entries.map { it.name }
        val moved = moveShortcut(order, order.first(), order.last())
        assertEquals(order.drop(1) + order.first(), moved)
        assertEquals(order, moveShortcut(moved, order.first(), order[1]))
        assertEquals(order, moveShortcut(order, "missing", order[0]))
    }
}
