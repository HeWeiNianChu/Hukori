package com.hewei.hukori.screentools.inspire

import org.junit.Assert.assertEquals
import org.junit.Test

class HukoriTextCharactersTest {
    @Test fun keepsSupplementaryCharactersAndCombiningMarksSelectable() {
        assertEquals(listOf("中", "文", "A\u0301", "🙂", "\r\n", "B"),
            HukoriTextCharacters.split("中文A\u0301🙂\r\nB"))
    }

    @Test fun keepsJoinedEmojiModifiersAndFlagsTogether() {
        assertEquals(listOf("👩🏽‍💻", "🇨🇳", "🇬🇧", "1️⃣", "!"),
            HukoriTextCharacters.split("👩🏽‍💻🇨🇳🇬🇧1️⃣!"))
    }

    @Test fun selectionReplacementDoesNotLeaveHalfOfAnEmoji() {
        val parts = HukoriTextCharacters.split("a👨‍👩‍👧‍👦e\u0301z")
        assertEquals("a选中z", (parts.take(1) + "选中" + parts.drop(3)).joinToString(""))
        assertEquals("a👨‍👩‍👧‍👦e\u0301z", parts.joinToString(""))
    }

    @Test fun emptyAndUnpairedInputAreLossless() {
        assertEquals(emptyList<String>(), HukoriTextCharacters.split(""))
        val input = "x\uD83Dy\uDC00"
        assertEquals(input, HukoriTextCharacters.split(input).joinToString(""))
    }
}
