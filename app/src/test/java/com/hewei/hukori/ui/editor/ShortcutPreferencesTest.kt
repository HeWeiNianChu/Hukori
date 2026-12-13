package com.hewei.hukori.ui.editor

import org.junit.Assert.*
import org.junit.Test

class ShortcutPreferencesTest {
    @Test fun customStringsAndDeletionsSurviveNormalizationAndReset() {
        val layout = ShortcutLayout(3, 2, listOf("SEARCH", "SEARCH", "removed"), listOf("=>", "😀", "}", "=", "=>", "\n"))
        val normalized = layout.normalized()
        assertEquals(listOf("=>", "😀", "}", "="), normalized.characters)
        assertEquals(EditorShortcut.entries.size, normalized.actions.size)
        assertEquals("SEARCH", normalized.actions.first())
        assertEquals(listOf("=", "}", "=>", "😀"), normalized.resetArrangement().characters)
        assertEquals(emptyList<String>(), ShortcutLayout(characters = emptyList()).normalized().characters)
        assertEquals(DefaultEditorSymbols.reversed(), ShortcutLayout(characters = DefaultEditorSymbols.reversed()).normalized().characters)
    }
    @Test fun unicodeLimitCountsCodePointsAndRejectsAmbiguousStorage() {
        assertNull(shortcutCharacterError("😀".repeat(8)))
        assertNotNull(shortcutCharacterError("😀".repeat(9)))
        listOf("", "  ", "x\r", "a\n", "\t", "a\u001fb", "a\u2028b", "\uD800").forEach { assertNotNull(it, shortcutCharacterError(it)) }
        assertNotNull(shortcutCharacterError("==", listOf("==")))
        assertNull(shortcutCharacterError("==", listOf("=="), "=="))
        assertNull(shortcutCharacterError(" x "))
    }
    @Test fun resetsAreScopedAndReorderKeepsExactContents() {
        val value = EditorPreferences(27, 8, true, false, true, false, true, false)
        assertEquals(value.copy(textSize = 15, tabWidth = 4, useTabs = false), value.resetTypography())
        assertEquals(EditorPreferences(textSize = 27, tabWidth = 8, useTabs = true), value.resetDisplay())
        assertEquals(listOf("=", "&&", "😀"), moveShortcut(listOf("&&", "=", "😀"), "&&", "="))
    }
    @Test fun hidingPreservesOrderAndCustomCharactersUntilReset() {
        val original = ShortcutLayout(actions = EditorShortcut.entries.map { it.name }.reversed(), characters = listOf("=>", "=", "😀"))
        val hidden = original.copy(hiddenActions = setOf("SEARCH"), hiddenCharacters = setOf("=>"))
        assertEquals(original.actions, hidden.normalized().actions)
        assertEquals(listOf("=", "😀"), hidden.visibleCharacters)
        assertFalse("SEARCH" in hidden.visibleActions)
        assertTrue(hidden.copy(showActions = false, showCharacters = false).visibleActions.isEmpty())
        assertTrue(hidden.copy(showActions = false, showCharacters = false).visibleCharacters.isEmpty())
        val renamed = hidden.replaceCharacter("=>", "&&").normalized()
        assertTrue("&&" in renamed.characters && "&&" in renamed.hiddenCharacters)
        assertFalse("=>" in renamed.hiddenCharacters)
        val reset = renamed.copy(showActions = false).resetArrangement()
        assertTrue(reset.showActions && reset.showCharacters)
        assertTrue(reset.hiddenActions.isEmpty() && reset.hiddenCharacters.isEmpty())
        assertTrue("&&" in reset.visibleCharacters)
        assertTrue(reset.actions.indexOf("SEARCH") < reset.actions.indexOf("GOTO"))
    }
}
