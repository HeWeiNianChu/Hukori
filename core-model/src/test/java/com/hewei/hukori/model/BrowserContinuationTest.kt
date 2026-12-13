package com.hewei.hukori.model
import org.junit.Assert.*
import org.junit.Test
class BrowserContinuationTest {
    @Test fun leavingOrManualChoiceRevokesQueuedAutomaticOpen() {
        val owner=BrowserContinuation();owner.begin("first")
        val automatic=owner.request(true)!!
        val manual=owner.request(false)!!
        assertFalse(owner.current(automatic));assertTrue(owner.current(manual))
        owner.leave();assertFalse(owner.current(manual));assertNull(owner.request(true))
        assertNotNull(owner.request(false))
    }
    @Test fun nextOccurrenceAndDoubleClickCannotOpenPreviousLink() {
        val owner=BrowserContinuation();owner.begin("first")
        val old=owner.request(true)!!;owner.begin("second")
        assertFalse(owner.opened(old));val next=owner.request(true)!!
        assertTrue(owner.opened(next));assertFalse(owner.opened(next));assertNull(owner.request(false))
    }
}
