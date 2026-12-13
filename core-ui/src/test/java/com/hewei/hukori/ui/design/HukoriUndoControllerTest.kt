package com.hewei.hukori.ui.design

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HukoriUndoControllerTest {
    @Test
    fun undoRestoresStateWithoutRunningCommit() {
        val controller = HukoriUndoController()
        var restored = 0
        var committed = 0

        val id = controller.showUndo(
            message = "已删除「测试动作」",
            onUndo = { restored++ },
            onCommit = { committed++ },
        )
        assertNotNull(controller.current)
        assertEquals(id, controller.current?.id)

        assertTrue(controller.undo(id))
        assertNull(controller.current)
        assertEquals(1, restored)
        assertEquals(0, committed)

        // Subsequent commit or undo on settled entry is a no-op
        assertFalse(controller.commitPending(id))
        assertFalse(controller.undo(id))
        assertEquals(1, restored)
        assertEquals(0, committed)
    }

    @Test
    fun timeoutOrSupersedingEntryCommitsPreviousPendingActionExactlyOnce() {
        val controller = HukoriUndoController()
        val events = mutableListOf<String>()

        val firstId = controller.showUndo(
            message = "已删除「第一项」",
            onUndo = { events += "undo-1" },
            onCommit = { events += "commit-1" },
        )
        val secondId = controller.showUndo(
            message = "已删除「第二项」",
            onUndo = { events += "undo-2" },
            onCommit = { events += "commit-2" },
        )

        // Superseding immediately commits firstId
        assertEquals(listOf("commit-1"), events)
        assertFalse(controller.undo(firstId))
        assertEquals(secondId, controller.current?.id)

        // Commit secondId on timeout
        assertTrue(controller.commitPending(secondId))
        assertNull(controller.current)
        assertEquals(listOf("commit-1", "commit-2"), events)
    }
}
