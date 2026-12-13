package com.hewei.hukori.hook

import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.model.InputNodeReference
import com.hewei.hukori.model.ScreenNode
import com.hewei.hukori.runtime.InputActionFailure
import com.hewei.hukori.runtime.RunToken
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException

class SystemNodeTextEditRouteTest {
    private val target = InputNodeReference(0, 0, 7, 41, "99", "owned.editor")
    private val actions = mapOf("COPY" to AccessibilityNodeInfo.ACTION_COPY,
        "CUT" to AccessibilityNodeInfo.ACTION_CUT, "PASTE" to AccessibilityNodeInfo.ACTION_PASTE)
    private fun node() = ScreenNode("99", 7, 41, packageName = "owned.editor", editable = true,
        visible = true, enabled = true, focused = true, actions = actions.values.associate { it.toString() to null })

    @Test fun nativeAndVirtualNodeIdsSubmitOneAdvertisedActionWithoutConnection() {
        for ((operation, action) in actions) for (id in listOf("99", "4294967395")) {
            val current = node().copy(id = id)
            val route = requireNotNull(SystemNodeTextEditRoute.prepare(target.copy(nodeId = id), current, operation))
            var submits = 0
            assertTrue(route.execute({ current }, {}, { submitted, arguments ->
                assertEquals(action, submitted); assertTrue(arguments.isEmpty()); submits++; true
            }))
            assertEquals(1, submits)
        }
    }

    @Test fun unadvertisedAndEnhancedSourcesAreNotClaimedAsSystemRoutes() {
        assertNull(SystemNodeTextEditRoute.prepare(target, node().copy(actions = emptyMap()), "COPY"))
        assertNull(SystemNodeTextEditRoute.prepare(target.copy(source = "APP_NODE"), node(), "COPY"))
        assertNull(SystemNodeTextEditRoute.prepare(target, node().copy(source = "APP_NODE"), "COPY"))
        for (operation in listOf("SELECT_ALL", "SELECT_ALL_PASTE", "UNDO", "REDO", "START_SELECTION", "STOP_SELECTION"))
            assertNull(SystemNodeTextEditRoute.prepare(target, node(), operation))
    }

    @Test fun changedIdentityFocusEditabilityAndAdvertisedCapabilityRejectBeforeSubmission() {
        val route = requireNotNull(SystemNodeTextEditRoute.prepare(target, node(), "COPY"))
        val changed = listOf(node().copy(id = "100"), node().copy(windowId = 8),
            node().copy(windowGeneration = 42), node().copy(packageName = "other.editor"),
            node().copy(source = "APP_NODE"), node().copy(focused = false), node().copy(editable = false),
            node().copy(visible = false), node().copy(enabled = false), node().copy(actions = emptyMap()))
        var submits = 0
        for (current in changed) assertThrows(IllegalStateException::class.java) {
            route.execute({ current }, {}, { _, _ -> submits++; true })
        }
        assertEquals(0, submits)
    }

    @Test fun passwordsRejectExtractionAtPreparationAndExecutionButAllowPaste() {
        val password = node().copy(password = true)
        for (operation in listOf("COPY", "CUT")) {
            assertThrows(IllegalArgumentException::class.java) { SystemNodeTextEditRoute.prepare(target, password, operation) }
            val route = requireNotNull(SystemNodeTextEditRoute.prepare(target, node(), operation))
            assertThrows(IllegalArgumentException::class.java) { route.execute({ password }, {}, { _, _ -> fail("must not submit"); false }) }
        }
        assertTrue(requireNotNull(SystemNodeTextEditRoute.prepare(target, password, "PASTE"))
            .execute({ password }, {}, { action, _ -> action == AccessibilityNodeInfo.ACTION_PASTE }))
    }

    @Test fun falseAndLostReplyRemainUnknownWithoutASecondSubmission() {
        val route = requireNotNull(SystemNodeTextEditRoute.prepare(target, node(), "CUT"))
        var submits = 0
        val failure = assertThrows(InputActionFailure::class.java) {
            route.execute(::node, {}, { _, _ -> submits++; false })
        }
        assertEquals("UNKNOWN", failure.phase); assertEquals(1, submits)
        val lostReply = IllegalStateException("reply lost after mutation")
        assertSame(lostReply, assertThrows(IllegalStateException::class.java) {
            route.execute(::node, {}, { _, _ -> submits++; throw lostReply })
        })
        assertEquals(2, submits)
    }

    @Test fun cancellationAfterRefreshCannotSubmitAndDoesNotCreateAReplacementRoute() {
        val route = requireNotNull(SystemNodeTextEditRoute.prepare(target, node(), "PASTE"))
        val token = RunToken()
        var submits = 0
        assertThrows(CancellationException::class.java) {
            route.execute({ node().also { token.cancelled = true } }, token::check, { _, _ -> submits++; true })
        }
        assertEquals(0, submits)
    }
}
