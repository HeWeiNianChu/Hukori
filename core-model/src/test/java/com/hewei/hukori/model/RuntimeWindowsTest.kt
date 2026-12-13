package com.hewei.hukori.model

import org.junit.Assert.*
import org.junit.Test

class RuntimeWindowsTest {
    @Test fun generalSystemIdentityDoesNotGrantActivityOrSpecialServiceTokens() {
        listOf(1, 2, 1000, 2035, 2011, 2012, 2013, 2000, 2040).forEach {
            assertTrue("type $it", RuntimeWindows.unavailable(it, false).isNotEmpty())
        }
        listOf(2005, 2006, 2015).forEach { assertTrue(RuntimeWindows.unavailable(it, false).contains("不可交互")) }
        RuntimeWindows.interactiveTypes.forEach { assertEquals("type $it", "", RuntimeWindows.unavailable(it, false)) }
    }

    @Test fun applicationSelectionKeepsItsOnlyOverlayType() {
        val selection = RuntimeWindowQuery(RuntimeWindowPurpose.SCREENSHOT_SELECTION, application = true)
        ScreenshotAction.windowTypes.keys.forEach { type ->
            assertEquals(type == 2038, RuntimeWindows.unavailable(type, selection).isEmpty())
        }
        val applicationPurposes = setOf(RuntimeWindowPurpose.SCREENSHOT_SELECTION,
            RuntimeWindowPurpose.SCREEN_COPY, RuntimeWindowPurpose.SCREEN_DRAWBOARD)
        applicationPurposes.forEach { purpose ->
            ScreenshotAction.windowTypes.keys.forEach { type ->
                assertEquals("$purpose / $type", type == 2038,
                    RuntimeWindows.unavailable(type, selection.copy(purpose = purpose)).isEmpty())
            }
        }
        RuntimeWindowPurpose.entries.filterNot { it in applicationPurposes }.forEach {
            assertTrue(RuntimeWindows.unavailable(2038, selection.copy(purpose = it)).isNotEmpty())
        }
    }

    @Test fun purposeCaptureAndDefaultTypesStayDistinct() {
        val picker = RuntimeWindowQuery(RuntimeWindowPurpose.INPUT_PICKER)
        RuntimeWindows.interactiveTypes.forEach { assertEquals(it == 2038, RuntimeWindows.unavailable(it, picker).isEmpty()) }
        for (purpose in listOf(RuntimeWindowPurpose.SCREENSHOT_SELECTION, RuntimeWindowPurpose.SCREENSHOT_FEEDBACK)) {
            val query = RuntimeWindowQuery(purpose)
            assertEquals("", RuntimeWindows.unavailable(ScreenshotSpec().windowType, query))
            assertTrue(RuntimeWindows.unavailable(2035, query).contains("token"))
            assertTrue(RuntimeWindows.unavailable(2010, query.copy(capture = DialogCapture.SURFACE)).isNotEmpty())
        }
        DialogCapture.entries.forEach {
            assertEquals("", RuntimeWindows.unavailable(DialogStyle().windowType, RuntimeWindowQuery(capture = it)))
        }
        assertEquals(2008, DialogStyle().windowType)
        assertEquals(2010, ScreenshotSpec().windowType)
    }
}
