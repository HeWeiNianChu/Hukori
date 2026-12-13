package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test

class AppInfoFocusTest {
    @Test fun activityIdentityStaysWithItsFocusedUserAndDisplay() {
        val rows = listOf(AppInfoFocusedTask(0, 0, "same.app", true, "same.app.Home"),
            AppInfoFocusedTask(10, 3, "same.app", true, "same.app.Search"))
        assertEquals(AppInfoFocusedActivity("same.app", "same.app.Search"), AppInfoFocus.activity(rows, 10, 3))
        assertEquals(AppInfoFocusedActivity("same.app", "same.app.Home"), AppInfoFocus.activity(rows, 0, 0))
        assertNull(AppInfoFocus.activity(rows, 0, 3))
    }
    @Test fun recencyIsNotFocusAndEachDisplayAndUserAreIndependent() {
        val rows = listOf(AppInfoFocusedTask(0, 0, "recent.but.not.focused", false),
            AppInfoFocusedTask(10, 3, "work.focused", true), AppInfoFocusedTask(0, 0, "actual.focused", true))
        assertEquals("actual.focused", AppInfoFocus.packageName(rows, 0, 0))
        assertEquals("work.focused", AppInfoFocus.packageName(rows, 10, 3))
        assertNull(AppInfoFocus.packageName(rows, 0, 3))
        assertNull(AppInfoFocus.packageName(rows, 0, 5))
    }
    @Test fun missingAndAmbiguousFocusNeverInventAnApp() {
        assertNull(AppInfoFocus.packageName(listOf(AppInfoFocusedTask(0, 0, "recent", false)), 0, 0))
        assertNull(AppInfoFocus.packageName(listOf(AppInfoFocusedTask(0, 0, null, true)), 0, 0))
        assertThrows(IllegalStateException::class.java) {
            AppInfoFocus.packageName(listOf(AppInfoFocusedTask(0, 0, "one", true), AppInfoFocusedTask(0, 0, "two", true)), 0, 0)
        }
        assertThrows(IllegalArgumentException::class.java) { AppInfoFocus.packageName(List(128) { AppInfoFocusedTask(0, 0, "many", false) }, 0, 0) }
    }
}
