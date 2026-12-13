package com.hewei.hukori

import org.junit.Assert.*
import org.junit.Test

class PredictiveBackStateTest {
    @Test fun `cold start restores disabled preference before the first window`() {
        val applied = mutableListOf<Boolean>()
        val state = PredictiveBackState(true, false, { error("unchanged cache") }) { applied += it; true }
        state.applySaved(false)
        assertEquals(listOf(false), applied)
        assertEquals(PredictiveBackMode(false, true), state.mode.value)
    }

    @Test fun `first upgrade reconciles cache and repeated emissions cannot recreate again`() {
        val applied = mutableListOf<Boolean>()
        val cached = mutableListOf<Boolean>()
        val state = PredictiveBackState(true, true, { cached += it }) { applied += it; true }
        state.applySaved(false)
        state.applySaved(false)
        assertEquals(listOf(true, false), applied)
        assertEquals(listOf(false), cached)
        assertFalse(state.mode.value.enabled)
        state.applySaved(true)
        assertEquals(listOf(true, false, true), applied)
        assertTrue(state.mode.value.enabled)
    }

    @Test fun `platform failure preserves desired cache and disables progress without retry loops`() {
        val cached = mutableListOf<Boolean>()
        var calls = 0
        val state = PredictiveBackState(true, true, { cached += it }) { ++calls == 1 }
        state.applySaved(false)
        assertFalse(state.mode.value.platformManaged)
        assertTrue(state.takeFailureNotice())
        assertFalse(state.takeFailureNotice())
        state.applySaved(true)
        state.applySaved(false)
        assertEquals(2, calls)
        assertEquals(listOf(false, true, false), cached)
        val restarted = PredictiveBackState(true, cached.last(), {}) { true }
        assertEquals(PredictiveBackMode(false, true), restarted.mode.value)
    }

    @Test fun `missing platform bridge falls back at cold start`() {
        val state = PredictiveBackState(true, false, {}) { false }
        state.applySaved(true)
        assertFalse(state.mode.value.platformManaged)
        assertTrue(state.takeFailureNotice())
        assertFalse(state.takeFailureNotice())
    }

    @Test fun `older systems never load hidden APIs`() {
        val state = PredictiveBackState(false, true, {}) { error("unsupported platform") }
        state.applySaved(false)
        assertFalse(state.mode.value.platformManaged)
        assertFalse(state.takeFailureNotice())
    }
}

