package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class ScreenToolCharactersTest {
    private val node = ScreenNode("1", 2, 3, packageName = "owned.app", className = "TextView", text = "a😀中",
        boundsInScreen = ScreenRect(0, 0, 100, 20), visibleRegions = listOf(ScreenRect(0, 0, 100, 20)))
    private val bounds = listOf(ScreenRect(0, 0, 10, 20), ScreenRect(10, 0, 30, 20), null, ScreenRect(30, 0, 50, 20))

    @Test fun unicodeOffsetsAndUnavailableExtraDataRemainDistinct() {
        val located = node.copy(characterBounds = bounds)
        val result = ScreenToolCharacters.merge(node, located)
        assertEquals(node.text!!.length, result.characterBounds!!.size)
        assertEquals(bounds, result.characterBounds); assertEquals(node.text, result.text)
        assertNull(ScreenToolCharacters.merge(located, node).characterBounds)
    }

    @Test fun changedIdentityTextAndGeometryDiscardOnlyTheExtraData() {
        val candidates = listOf(node.copy(text = "b😀中"), node.copy(windowGeneration = 4), node.copy(password = true),
            node.copy(visible = false), node.copy(packageName = "another.app"), node.copy(className = "EditText"),
            node.copy(boundsInScreen = ScreenRect(10, 0, 110, 20)), node.copy(visibleRegions = listOf(ScreenRect(0, 0, 50, 20))))
        for (candidate in candidates) {
            val merged = ScreenToolCharacters.merge(node, candidate.copy(characterBounds = bounds))
            assertNull(merged.characterBounds); assertEquals(node, merged)
        }
    }
}
