package com.hewei.hukori.screentools

import com.hewei.hukori.screentools.inspire.imageeditor.model.*
import com.hewei.hukori.screentools.inspire.imageeditor.state.*
import org.junit.Assert.*
import org.junit.Test

class EditorSessionTest {
    private fun stroke(id: String, points: List<EditorPoint> = listOf(EditorPoint(1f,2f))) = EditAction.Doodle(id, points, 0xff112233.toInt(), 8f)
    @Test fun keepsAllSevenShapeModesAndIndependentUndoRedoWithoutRewritingTheStroke() {
        val session = EditorSession()
        ShapeType.entries.forEach { type -> assertTrue(session.addAction(EditAction.Shape(type.name,type,EditorPoint(1f,1f),EditorPoint(8f,8f),0,2f))) }
        assertEquals(7,session.state.undoStack.size)
        repeat(7) { session.undo() }; assertFalse(session.state.canUndo); repeat(7) { session.redo() }
        assertEquals(ShapeType.entries,session.state.undoStack.map { (it as EditAction.Shape).type })
        session.close(); assertTrue(session.state.undoStack.isEmpty()); assertFalse(session.addAction(stroke("late")))
    }
    @Test fun rejectsWholeOverBudgetChangeWithoutSilentlyEvictingHistory() {
        val issues=mutableListOf<String>(); val session=EditorSession(HukoriEditorLimits(actions=2,pointsPerStroke=2),issues::add)
        assertTrue(session.addAction(stroke("a"))); assertTrue(session.addAction(stroke("b")))
        val before=session.state
        assertFalse(session.addAction(stroke("c"))); assertSame(before,session.state); assertEquals(1,issues.size)
        assertFalse(session.replaceActions(listOf(stroke("a",List(3){EditorPoint(1f,1f)}))))
        assertSame(before,session.state)
        session.undo(); assertTrue(session.addAction(stroke("c"))); assertFalse(session.state.canRedo)
    }
    @Test fun isolatesMutableInputsAndRejectsDuplicateIdentityInvalidCoordinatesAndTextBudget() {
        val points=mutableListOf(EditorPoint(1f,2f)); val session=EditorSession(HukoriEditorLimits(textUnits=3))
        session.addAction(stroke("one",points)); points.clear()
        assertEquals(1,(session.state.visibleActions.single() as EditAction.Doodle).points.size)
        assertFalse(session.addAction(stroke("one")))
        assertFalse(session.addAction(stroke("bad",listOf(EditorPoint(Float.NaN,0f)))))
        assertFalse(session.addAction(EditAction.Text("text","四个汉字",EditorPoint(0f,0f),0,12f)))
        assertThrows(UnsupportedOperationException::class.java) { (session.state.undoStack as MutableList<EditAction>).clear() }
    }
}
