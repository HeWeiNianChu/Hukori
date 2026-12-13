package com.hewei.hukori.screentools.inspire

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class HukoriNodeSelectionTest {
    private val whole = ScreenRect(0, 0, 200, 200)
    private fun node(id: String, text: String?, bounds: ScreenRect, parent: String? = null) =
        ScreenNode(id, 1, 1, parentId = parent, text = text, boundsInScreen = bounds, className = "android.widget.TextView")
    private fun selector(vararg nodes: ScreenNode) = HukoriNodeSelection(ScreenSnapshot(
        capturedAt = 0, capturedNanos = 0, durationNanos = 0, userId = 0, displayId = 0, generation = 1,
        windows = listOf(ScreenWindow(1, 0, 1, bounds = whole)), nodes = nodes.toList()))

    @Test fun tinyTapAndThinDragUseOriginalNodeBounds() {
        val a = ScreenRect(10, 10, 80, 30); val b = ScreenRect(10, 40, 80, 60)
        val s = selector(node("p", null, whole), node("a", "first", a, "p"), node("b", "second", b, "p"))
        assertEquals(a, s.resolve(ScreenRect(15, 15, 15, 15), 20f))
        assertEquals(ScreenRect(10, 10, 80, 60), s.resolve(ScreenRect(15, 10, 17, 60), 20f))
        assertNull(s.resolve(ScreenRect(210, 210, 210, 210), 20f))
    }

    @Test fun selectionDeduplicatesAncestorsBeforeClipping() {
        val s = selector(node("p", "first,second", whole),
            node("a", "first", ScreenRect(0, 0, 100, 30), "p"),
            node("b", "second", ScreenRect(0, 40, 100, 70), "p"))
        assertEquals("first", s.text(ScreenRect(0, 0, 100, 30)))
        assertEquals("first\nsecond", s.text(whole))
    }

    @Test fun passwordSummaryAndDescendantsNeverBecomeNodeText() {
        val s = selector(node("p", "secret summary", whole),
            node("password", "secret", ScreenRect(0, 0, 100, 30), "p").copy(password = true),
            node("child", "secret", ScreenRect(0, 0, 100, 30), "password"),
            node("public", "visible", ScreenRect(0, 50, 100, 80), "p"))
        assertEquals("visible", s.text(ScreenRect(0, 50, 100, 80)))
        assertThrows(IllegalArgumentException::class.java) { s.text(whole) }
    }

    @Test fun imageDescriptionsAreNotCopiedAndEmojiClippingStaysWhole() {
        val s = selector(node("img", null, ScreenRect(0, 0, 100, 30)).copy(className = "android.widget.ImageView", contentDescription = "photo"),
            node("emoji", "A😀B", ScreenRect(0, 50, 100, 70)).copy(characterBounds = listOf(
                ScreenRect(0, 50, 20, 70), ScreenRect(20, 50, 40, 70), null, ScreenRect(40, 50, 60, 70))))
        assertEquals("", s.text(ScreenRect(0, 0, 100, 30)))
        assertEquals("😀", s.text(ScreenRect(20, 50, 40, 70)))
    }

    @Test fun malformedHierarchyFailsWithoutUnboundedTraversal() {
        assertThrows(IllegalArgumentException::class.java) {
            selector(node("a", "a", whole, "b"), node("b", "b", whole, "a"))
        }
    }
}
