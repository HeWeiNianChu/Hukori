package com.hewei.hukori.ui.editor

import org.junit.Assert.*
import org.junit.Test

class ResultViewerStateTest {
    @Test fun summaryCannotReplaceFullDocumentDuringRestoration() {
        val state = ResultViewerState()
        state.accept("partial", complete = false)
        state.accept("  full\r\n\r\n😀\n", complete = true)
        state.accept("partial", complete = false)
        assertEquals("  full\r\n\r\n😀\n", state.text)
    }
    @Test fun detailsWaitUntilSelectionFinishesIncludingEmptyResults() {
        val state = ResultViewerState()
        state.accept("partial", complete = false)
        state.selecting = true
        state.accept("full", complete = true)
        assertEquals("partial", state.text)
        state.selecting = false
        state.accept("full", complete = true)
        assertEquals("full", state.text)
        state.accept("", complete = true)
        state.accept("stale", complete = false)
        assertEquals("", state.text)
    }
}
