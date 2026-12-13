package com.hewei.hukori.ui

import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.*
import org.junit.Test

class InputEditHistoryTest {
    @Test fun backAndForwardRestoreTextAndSelectionAndNewInputDiscardsForward() {
        val h=InputEditHistory("abcd")
        h.edit(TextFieldValue("abcd",TextRange(1,3)))
        assertFalse(h.canBack)
        h.insert("globalVarOf\$x")
        assertEquals("aglobalVarOf\$xd",h.value.text)
        h.back();assertEquals("abcd",h.value.text);assertEquals(TextRange(1,3),h.value.selection)
        h.forward();assertEquals("aglobalVarOf\$xd",h.value.text)
        h.back();h.insert("z");assertFalse(h.canForward);assertEquals("azd",h.value.text)
    }
    @Test fun imeCompositionIsOneEditAndUnchangedCommitDoesNotDuplicateHistory() {
        val h=InputEditHistory("")
        h.edit(TextFieldValue("n",TextRange(1),TextRange(0,1)))
        h.edit(TextFieldValue("ni",TextRange(2),TextRange(0,2)))
        h.edit(TextFieldValue("你",TextRange(1)))
        h.back();assertEquals("",h.value.text);assertFalse(h.canBack)
        h.forward();assertEquals("你",h.value.text)
        h.edit(TextFieldValue("你",TextRange(0)));assertTrue(h.canBack)
        h.back();assertEquals("",h.value.text)
    }
    @Test fun fieldsNeverShareHistoryAndExternalResetDoesNotRestoreOldText() {
        val first=InputEditHistory("first");val second=InputEditHistory("second")
        first.insert("!");assertFalse(second.canBack)
        first.external("recovered");assertFalse(first.canBack);assertFalse(first.canForward)
        first.back();assertEquals("recovered",first.value.text)
    }
    private fun snapshot(history: InputEditHistory): Any = with(InputEditHistory.Saver) {
        requireNotNull(object : SaverScope {
            override fun canBeSaved(value: Any): Boolean = true
        }.save(history))
    }

    @Test fun savedSelectionIsAnImmutableSnapshotNotAnAliasToLiveHistory() {
        val history = InputEditHistory("abcd")
        history.edit(TextFieldValue("abcd", TextRange(1, 3)))
        val saved = snapshot(history)
        // Ordinary blur changes the live cursor, never the earlier saved field snapshot.
        history.edit(TextFieldValue("abcd", TextRange(3)))
        history.insert("x")
        val restored = requireNotNull(InputEditHistory.Saver.restore(saved))
        assertEquals("abcd", restored.value.text)
        assertEquals(TextRange(1, 3), restored.value.selection)
        assertNull(restored.value.composition)
        assertFalse(restored.canBack)
        assertFalse(restored.canForward)
    }

    @Test fun savedHistoryKeepsDirectionalSelectionAndUndoRedoWithoutPublishingEdits() {
        val history = InputEditHistory("abcd")
        history.edit(TextFieldValue("abcd", TextRange(3, 1)))
        history.insert("X")
        history.back()
        val restored = requireNotNull(InputEditHistory.Saver.restore(snapshot(history)))
        assertEquals(TextRange(3, 1), restored.value.selection)
        assertTrue(restored.canForward)
        restored.forward()
        assertEquals("aXd", restored.value.text)
        restored.back()
        assertEquals("abcd", restored.value.text)
        assertEquals(TextRange(3, 1), restored.value.selection)
        // A restored editor is independent from the original field owner.
        restored.insert("Y")
        assertEquals("abcd", history.value.text)
        assertEquals(TextRange(3, 1), history.value.selection)
    }

    @Test fun nativeEditIsSavedBeforeItsAsynchronousObserverRuns() {
        val history = InputEditHistory("before")
        history.state.edit { replace(0, length, "draft国Ag"); selection = TextRange(1, 4) }
        // Simulates immediate CapturedAnimatedVisibility removal in the same input frame.
        val saved = with(InputEditHistory.Saver) { SaverScope { true }.save(history) }!!
        val restored = InputEditHistory.Saver.restore(saved)!!
        assertEquals("draft国Ag", restored.state.text.toString())
        assertEquals(TextRange(1, 4), restored.state.selection)
        assertTrue(restored.canBack)
        restored.back()
        assertEquals("before", restored.state.text.toString())
        restored.forward()
        assertEquals("draft国Ag", restored.state.text.toString())
        assertEquals(TextRange(1, 4), restored.state.selection)
    }

    @Test fun unchangedModelEchoPreservesNativeSelectionAndHistory() {
        val history = InputEditHistory("abcd")
        history.state.edit { selection = TextRange(1, 3) }
        history.observe()
        history.insert("国")
        history.external("a国d")
        assertTrue(history.canBack)
        history.back()
        assertEquals(TextRange(1, 3), history.state.selection)
    }
}
