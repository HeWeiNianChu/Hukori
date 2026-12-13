package com.hewei.hukori.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import top.yukonga.miuix.kmp.nav.core.NavKey

class RetiredRoutesTest {
    @Test fun soleRestoredRetiredRouteAlwaysHasAHomeDestination() {
        for (route in listOf(Route.NodeRunSettings("draft", "node", false), Route.ScreenInstances)) {
            val stack = mutableListOf<NavKey>(route)
            retireLegacyRoutes(stack)
            assertEquals(listOf(Route.Home), stack)
        }
    }

    @Test fun mixedRetiredEntriesKeepLiveDestinationsAndTheirOrder() {
        val editor = Route.Editor("owned-rule", visitId = "owned-visit")
        val stack = mutableListOf<NavKey>(Route.Home, Route.NodeRunSettings("draft", "node", true),
            editor, Route.ScreenInstances, Route.Theme)
        retireLegacyRoutes(stack)
        assertEquals(listOf(Route.Home, editor, Route.Theme), stack)
    }

    @Test fun delayedOrRepeatedCleanupCannotPopANewPage() {
        val stack = mutableListOf<NavKey>(Route.NodeRunSettings("draft", "node", false))
        retireLegacyRoutes(stack)
        stack.add(Route.Theme)
        retireLegacyRoutes(stack)
        assertEquals(listOf(Route.Home, Route.Theme), stack)
    }
}
