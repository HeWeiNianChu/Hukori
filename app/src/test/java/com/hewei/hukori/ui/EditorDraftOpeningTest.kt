package com.hewei.hukori.ui

import com.hewei.hukori.model.CapabilityKind
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import top.yukonga.miuix.kmp.nav.core.NavKey

class EditorDraftOpeningTest {
    /** Stack-trace recovery may copy an exception, retaining the original as its cause. */
    private fun assertPreservedFailure(expected: Throwable, actual: Throwable?) {
        val failure = requireNotNull(actual) { "The original failure must remain visible" }
        assertEquals(expected.javaClass, failure.javaClass)
        assertEquals(expected.message, failure.message)
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var cause: Throwable? = failure
        while (cause != null && visited.add(cause)) {
            if (cause === expected) return
            cause = cause.cause
        }
        fail("Failure lost its original cause: $failure")
    }

    @Test fun acceptedDraftBelongsToItsPage() = runBlocking {
        val draft = Any()
        var discarded = 0
        openEditorDraft({ draft }, { discarded++ }) { assertSame(draft, it); true }
        assertEquals(0, discarded)
    }

    @Test fun rejectedPresentationDiscardsExactlyOnce() = runBlocking {
        val draft = Any()
        var discarded = 0
        openEditorDraft({ draft }, { assertSame(draft, it); discarded++ }) { false }
        assertEquals(1, discarded)
    }

    @Test fun cancelledCallerDoesNotStartAcquisition() = runBlocking {
        val owner = Job().also { it.cancel() }
        var acquired = false
        val opening = CoroutineScope(coroutineContext + owner).launch(start = CoroutineStart.UNDISPATCHED) {
            openEditorDraft({ acquired = true; Any() }, { error("Nothing to discard") }) { true }
        }
        opening.join()
        assertFalse(acquired)
    }

    @Test fun cancellationDuringAcquisitionRetiresTheReturnedDraft() = runBlocking {
        val created = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val draft = Any()
        var discarded = 0
        var presented = false
        val opening = launch {
            openEditorDraft({ created.complete(Unit); release.await(); draft }, {
                assertSame(draft, it)
                // Cleanup must still have an active job even after its caller was cancelled.
                currentCoroutineContext().ensureActive()
                discarded++
            }) { presented = true; true }
        }
        created.await()
        opening.cancel()
        release.complete(Unit)
        opening.join()
        assertTrue(opening.isCancelled)
        assertFalse(presented)
        assertEquals(1, discarded)
    }

    @Test fun cancellationAtDispatchedReturnDoesNotLoseTheDraft() = runBlocking {
        val owner = Job()
        var discarded = 0
        val opening = CoroutineScope(coroutineContext + owner).launch {
            openEditorDraft({ owner.cancel(); Any() }, { discarded++ }) {
                error("Cancelled owner must not present")
            }
        }
        opening.join()
        assertTrue(opening.isCancelled)
        assertEquals(1, discarded)
    }

    @Test fun cancellationDuringPreparationDiscardsWithoutPresentation() = runBlocking {
        val preparing = CompletableDeferred<Unit>()
        var discarded = 0
        val opening = launch {
            openEditorDraft({ Any() }, { discarded++ }) {
                preparing.complete(Unit)
                awaitCancellation()
            }
        }
        preparing.await()
        opening.cancelAndJoin()
        assertEquals(1, discarded)
    }

    @Test fun failedPreparationRetainsItsErrorAndDiscardsOnce() = runBlocking {
        val problem = IllegalStateException("definition unavailable")
        var discarded = 0
        val result = runCatching {
            openEditorDraft({ Any() }, { discarded++ }) { throw problem }
        }
        assertPreservedFailure(problem, result.exceptionOrNull())
        assertEquals(1, discarded)
    }

    @Test fun failedAcquisitionDoesNotDiscardAnUnownedResource() = runBlocking {
        val problem = IllegalStateException("creation failed")
        var discarded = 0
        val result = runCatching {
            openEditorDraft<Any>({ throw problem }, { discarded++ }) { true }
        }
        assertPreservedFailure(problem, result.exceptionOrNull())
        assertEquals(0, discarded)
    }

    @Test fun cleanupFailureDoesNotReplaceThePreparationFailure() = runBlocking {
        val problem = IllegalStateException("definition unavailable")
        val cleanup = IllegalStateException("cleanup failed")
        val result = runCatching {
            openEditorDraft({ Any() }, { throw cleanup }) { throw problem }
        }
        assertPreservedFailure(problem, result.exceptionOrNull())
        assertEquals(1, problem.suppressed.size)
        assertPreservedFailure(cleanup, problem.suppressed.single())
    }

    @Test fun cleanupFailureRemainsVisibleAfterRejectedPresentation() = runBlocking {
        val cleanup = IllegalStateException("cleanup failed")
        val result = runCatching {
            openEditorDraft({ Any() }, { throw cleanup }) { false }
        }
        assertPreservedFailure(cleanup, result.exceptionOrNull())
    }

    @Test fun currentPendingOrSheetOwnerCannotBeDiscarded() {
        assertFalse(canRetireRejectedNodeDraft("child", "child", null, emptyList()))
        assertFalse(canRetireRejectedNodeDraft("child", null, "child", emptyList()))
        assertTrue(canRetireRejectedNodeDraft("unowned", "pending", "sheet", listOf(Route.Home)))
    }

    @Test fun everyRouteHoldingTheDraftProtectsItIncludingCoveredParents() {
        val key = "child"
        val routes: List<NavKey> = listOf(
            Route.Capabilities(CapabilityKind.ACTION, key),
            Route.CapabilityInstance(key, "node", CapabilityKind.ACTION),
            Route.ScriptEditor(key), Route.HookEditor(key),
            Route.NodeCollection(key, "fields"), Route.NodeReference(key, NodeReferenceTopic.WINDOW_TYPES),
            Route.ApplicationPicker(key), Route.ApplicationFieldPicker(key, "packages", true), Route.NotificationOrder(key, "node", "messages", "messages"),
            Route.NotificationIcon(key, "node", "icon"), Route.DialogOrder(key, "node", "fields", "fields"),
            Route.FlowOrder(key, "node", "actions"), Route.Clipboard(draftKey = key),
            Route.ActionOrder(key), Route.ComponentIconPicker(key), Route.CommandParameters(key),
            Route.IconPicker(key), Route.CommandOptions(key), Route.NodeRunSettings(key, "node", false),
        )
        routes.forEach { route ->
            assertFalse("Draft owned by $route", canRetireRejectedNodeDraft(key, null, null, listOf(Route.Home, route, Route.Theme)))
            assertTrue(canRetireRejectedNodeDraft("other", null, null, listOf(route)))
        }
    }
    @Test fun applicationSelectorRequiresVisibleOwnerAndNoExistingSelector() {
        val owner = Route.CapabilityInstance("child", "node", CapabilityKind.ACTION)
        val page = listOf<NavKey>(Route.Home, owner)
        assertTrue(canOpenNodeApplicationPicker("child", null, page))
        assertFalse(canOpenNodeApplicationPicker("other", null, page))
        assertFalse(canOpenNodeApplicationPicker("child", null, page + Route.Theme))
        assertFalse(canOpenNodeApplicationPicker("child", null, emptyList()))
        assertFalse(canOpenNodeApplicationPicker("", "", page))
        assertTrue(canOpenNodeApplicationPicker("sheet", "sheet", page))
        assertFalse(canOpenNodeApplicationPicker("child", "sheet", page))
        assertFalse(canOpenNodeApplicationPicker("sheet", "sheet", page + Route.ApplicationPicker("sheet")))
        assertFalse(canOpenNodeApplicationPicker("child", null, page + Route.ApplicationPicker("child") + owner))
    }

    @Test fun applicationSelectorDuplicateTapAddsOneRouteAndReturnAllowsReopen() {
        val stack = mutableListOf<NavKey>(Route.Home, Route.CapabilityInstance("child", "node", CapabilityKind.CONDITION))
        fun open() { if(canOpenNodeApplicationPicker("child", null, stack)) stack.add(Route.ApplicationPicker("child")) }
        open();open()
        assertEquals(3, stack.size)
        val previousVisit = stack.removeAt(stack.lastIndex) as Route.ApplicationPicker
        open()
        val reopened = stack.last() as Route.ApplicationPicker
        assertEquals("child", reopened.editKey)
        assertNotEquals(previousVisit.visitId, reopened.visitId)
        assertEquals(3, stack.size)
    }

    @Test fun applicationFieldSelectorKeepsVisibleOwnerAndDuplicateBoundaries() {
        val owner = Route.CapabilityInstance("child", "node", CapabilityKind.ACTION)
        val page = listOf<NavKey>(Route.Home, owner)
        assertTrue(canOpenNodeApplicationFieldPicker("child", "packages", null, page))
        assertFalse(canOpenNodeApplicationFieldPicker("other", "packages", null, page))
        assertFalse(canOpenNodeApplicationFieldPicker("child", "", null, page))
        assertFalse(canOpenNodeApplicationFieldPicker("child", "packages", null, page + Route.Theme))
        val picker = Route.ApplicationFieldPicker("child", "packages", true)
        assertFalse(canOpenNodeApplicationFieldPicker("child", "packages", "child", page + picker))
        assertFalse(canOpenNodeApplicationFieldPicker("child", "packages", null, page + picker + owner))
        assertTrue(canOpenNodeApplicationFieldPicker("sheet", "packages", "sheet", page))
    }

}
