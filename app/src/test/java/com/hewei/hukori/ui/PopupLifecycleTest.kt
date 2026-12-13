package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.PopupAction
import org.junit.Assert.*
import org.junit.Test

class PopupLifecycleTest {
    @Test fun clickExecutesImmediatelyAndExitCannotCommitTwice() {
        val action = PopupAction(); var commits = 0
        assertTrue(action.execute { commits++ })
        assertFalse(action.execute { commits += 100 })
        assertEquals(1, commits)
        action.finish(); action.finish()
        assertEquals(1, commits)
        assertFalse(action.pending)
    }
    @Test fun cancellingWithoutAClickNeverRunsAnOperation() {
        val action = PopupAction()
        action.finish(); action.finish()
        assertFalse(action.pending)
    }
    @Test fun exceptionDoesNotPermanentlyDisableConfirmation() {
        val action = PopupAction()
        try { action.execute { error("failed") }; fail() } catch (_: IllegalStateException) { }
        assertFalse(action.pending)
        var retried = false
        assertTrue(action.execute { retried = true })
        assertTrue(retried)
    }
    @Test fun completedPopupCanHostANewRequest() {
        val action = PopupAction(); val committed = mutableListOf<String>()
        action.execute { committed += "first" }; action.finish()
        action.execute { committed += "second" }; action.finish()
        assertEquals(listOf("first", "second"), committed)
    }
}
