package com.hewei.hukori.hook

import com.hewei.hukori.model.SystemBarMode
import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test

class SystemBarImeDumpTest {
    private fun row(draws:Boolean, frame:String) = "  mNavigationBarController={mImeDrawsImeNavBar=$draws mNavigationBarFrame=$frame mShouldShowImeSwitcherWhenImeIsShown=false mDarkIntensity=0.0}"
    @Test fun absentRendererAndRemovedFrameHaveNoReservation() {
        for (text in listOf("mNavigationBarController=No-op implementation", row(false,"null"))) {
            val sample = SystemBarImeDump.parse(text)
            assertTrue(sample.matches(SystemBarMode.HIDE)); assertFalse(sample.matches(SystemBarMode.SHOW))
        }
    }
    @Test fun visibleViewFlagDoesNotProveParentOrSurfaceVisibility() {
        val sample = SystemBarImeDump.parse(row(true,"android.inputmethodservice.navigationbar.NavigationBarFrame{aab1 V.E...... ......ID 0,2400-1080,2440 #1020001}"))
        assertNull(sample.visible)
        assertThrows(CapabilityUnavailable::class.java) { sample.matches(SystemBarMode.SHOW) }
    }
    @Test fun invisibleFrameWithRendererDoesNotPretendZeroReservation() {
        val sample = SystemBarImeDump.parse(row(true,"NavigationBarFrame{aab1 G.E...... ......ID 0,2400-1080,2440}"))
        assertEquals(false,sample.visible); assertNull(sample.reserved)
        assertThrows(CapabilityUnavailable::class.java) { sample.matches(SystemBarMode.HIDE) }
    }
    @Test fun duplicateMissingMalformedAndOversizedInputAreUnknownOrRejected() {
        for (text in listOf("unrelated",row(false,"null")+"\n"+row(false,"null"),row(true,"frame"),row(true,"NavigationBarFrame{abc V.E...... 0,0--1,2}")))
            assertNull(SystemBarImeDump.parse(text).visible)
        assertThrows(IllegalStateException::class.java) { SystemBarImeDump.read("x".repeat(25).byteInputStream(),20) }
    }
    @Test fun streamingDiscardsUnrelatedLinesAndAcceptsUnterminatedFinalRow() {
        val text = "unrelated=" + "s".repeat(16000) + "\n" + row(false,"null")
        assertTrue(SystemBarImeDump.read(text.byteInputStream()).matches(SystemBarMode.HIDE))
    }
}
