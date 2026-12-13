package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test

class ScreenMatchStateTest {
    private val selector = ScreenSelector(ScreenQuery(text = TextMatchSpec(listOf("target"))))
    private fun node(id: String, text: String = "target $id", parent: String? = null, children: List<String> = emptyList()) =
        ScreenNode(id, 1, 1, parentId = parent, childIds = children, text = text)
    private fun match(nodes: List<ScreenNode>, complete: Boolean = true) = selector.match(ScreenSnapshot(
        capturedAt = 0, capturedNanos = 0, durationNanos = 0, userId = 0, displayId = 0, generation = 1,
        windows = listOf(ScreenWindow(1, 0, 1, bounds = ScreenRect(0, 0, 100, 100))), nodes = nodes, complete = complete))
    @Test fun completeAndPartialSubsetsDoNotInventChanges() {
        val state=ScreenMatchState(100);val nodes=(1..20).map { node("$it") }
        assertEquals(ScreenOccurrence.APPEARED,state.apply(match(nodes)))
        repeat(100) { index -> assertNull(state.apply(match(nodes.filterIndexed { i,_ -> i%5==index%5 },false))) }
        assertNull(state.apply(match(nodes.reversed())))
    }
    @Test fun completeConvergenceDoesNotRepeatAnAlreadyObservedPartialChange() {
        val state=ScreenMatchState(100);val a=node("a");val b=node("b")
        state.apply(match(listOf(a)))
        assertEquals(ScreenOccurrence.CHANGED,state.apply(match(listOf(b),false)))
        assertNull(state.apply(match(listOf(b))))
        assertEquals(ScreenOccurrence.CHANGED,state.apply(match(listOf(a),false)))
        assertNull(state.apply(match(listOf(a))))
    }
    @Test fun completionCanRestoreUnchangedKnownNodesWithoutAnotherNotification() {
        val state=ScreenMatchState(100);val a=node("a");val b=node("b")
        state.apply(match(listOf(a,b)))
        val changed=b.copy(text="target changed")
        assertEquals(ScreenOccurrence.CHANGED,state.apply(match(listOf(changed),false)))
        assertNull(state.apply(match(listOf(a,changed))))
        assertEquals(ScreenOccurrence.CHANGED,state.apply(match(listOf(a))))
    }
    @Test fun observedParentEdgesRemoveDetachedDescendantsEvenInPartialTrees() {
        val state=ScreenMatchState(100)
        val root=node("root","",children=listOf("branch","b"));val branch=node("branch","","root",listOf("a"))
        val a=node("a",parent="branch");val b=node("b",parent="root")
        state.apply(match(listOf(root,branch,a,b)))
        assertEquals(ScreenOccurrence.CHANGED,state.apply(match(listOf(root.copy(childIds=listOf("b")),b),false)))
        assertNull(state.apply(match(listOf(root.copy(childIds=listOf("b")),b))))
        assertEquals(ScreenOccurrence.CHANGED,state.apply(match(listOf(root,branch,a,b),false)))
    }
    @Test fun observedNonMatchingNodeDoesNotStayInTheBaselineButUnknownDoesNotDisappear() {
        val state=ScreenMatchState(100);val a=node("a");val b=node("b")
        state.apply(match(listOf(a,b)))
        assertEquals(ScreenOccurrence.CHANGED,state.apply(match(listOf(a.copy(text="other"),b),false)))
        assertNull(state.apply(match(listOf(b.copy(text="other")),false)))
        assertEquals(ScreenOccurrence.CHANGED,state.apply(match(listOf(b),false)))
        assertEquals(ScreenOccurrence.DISAPPEARED,state.apply(match(emptyList())))
        assertEquals(ScreenOccurrence.APPEARED,state.apply(match(listOf(b))))
    }
    @Test fun literalNullAndActualNullAreDifferentContent() {
        val state=ScreenMatchState(100);val a=node("a").copy(contentDescription=null)
        state.apply(match(listOf(a)))
        assertEquals(ScreenOccurrence.CHANGED,state.apply(match(listOf(a.copy(contentDescription="null")))))
    }
}
