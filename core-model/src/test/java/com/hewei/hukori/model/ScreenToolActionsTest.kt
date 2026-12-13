package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test

class ScreenToolActionsTest {
    @Test fun defaultsKeepLiveCanvasWaitingAndSeparateHostFromDisplayAndWindowType() {
        val spec=ScreenToolSpec(); assertEquals(ScreenToolCanvas.LIVE,spec.canvas)
        assertEquals(ScreenToolCompletion.FINISHED,spec.completion); assertEquals("0",spec.displayId)
        ScreenToolActions.definitions.forEach { def ->
            val node=def.script!!; assertEquals(spec,ScreenToolActions.parse(node)); ScreenToolActions.validate(spec)
        }
        assertThrows(IllegalArgumentException::class.java) { ScreenToolActions.validate(spec.copy(host=ScreenToolHost.APPLICATION)) }
        ScreenToolActions.validate(spec.copy(host=ScreenToolHost.APPLICATION,windowType=2038))
        listOf(1,2005,2006,2015,2035).forEach { type -> assertThrows(IllegalArgumentException::class.java) { ScreenToolActions.validate(spec.copy(windowType=type)) } }
    }
    @Test fun newPurposesDoNotAllowApplicationDialogsOrAccessibilityTokens() {
        for (purpose in RuntimeWindowPurpose.entries) {
            val query=RuntimeWindowQuery(purpose=purpose,application=true)
            val allowed=purpose in setOf(RuntimeWindowPurpose.SCREENSHOT_SELECTION,RuntimeWindowPurpose.SCREEN_COPY,RuntimeWindowPurpose.SCREEN_DRAWBOARD)
            assertEquals(allowed,RuntimeWindows.unavailable(2038,query).isEmpty())
            assertTrue(RuntimeWindows.unavailable(2010,query).isNotEmpty())
            assertTrue(RuntimeWindows.unavailable(2035,query).isNotEmpty())
        }
    }
    @Test fun fullImageBudgetDoesNotReuseOrRelaxTheExistingThumbnailWire() {
        assertEquals(1440*3120*4,ScreenToolImageLimits.bytes(1440,3120))
        assertThrows(IllegalArgumentException::class.java) { ScreenToolImageLimits.bytes(Int.MAX_VALUE,2) }
        assertThrows(IllegalArgumentException::class.java) { ScreenToolImageLimits.bytes(8192,8192) }
        assertThrows(IllegalArgumentException::class.java) { ScreenToolImageLimits.bytes(0,100) }
    }
}
