package com.hewei.hukori.ui.design

import org.junit.Assert.*
import org.junit.Test

class PopupLifecycleTest {
    @Test fun closedPresentationCannotCommitAfterItsExitCallback() {
        val presentation = PopupPresentation()
        val action = presentation.current(true)
        var writes = 0
        presentation.current(false)
        action.finish()
        assertFalse(action.execute { writes++ })
        assertEquals(0, writes)
    }

    @Test fun reopeningRejectsOldCallbacksAndNewConfirmationIsSingleUse() {
        val presentation = PopupPresentation()
        val old = presentation.current(true)
        presentation.current(false)
        val current = presentation.current(true)
        var writes = 0
        assertTrue(current.execute { writes++ })
        old.finish()
        assertFalse(old.execute { writes++ })
        assertFalse(current.execute { writes++ })
        assertEquals(1, writes)
    }

    @Test fun disposalRevokesAnOtherwiseVisiblePresentation() {
        val action = PopupPresentation().current(true)
        action.deactivate()
        action.finish()
        assertFalse(action.execute { error("Disposed callback must not run") })
    }

    @Test fun failureCanBeRetriedOnlyWhileStillActive() {
        val presentation = PopupPresentation()
        val action = presentation.current(true)
        assertThrows(IllegalStateException::class.java) { action.execute { error("owned failure") } }
        assertTrue(action.execute {})
        presentation.current(false)
        action.finish()
        assertFalse(action.execute {})
    }
}
