package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class InputTargetSnapshotsTest {
    private val target = InputTargetSpec(kind = InputTargetKind.FOCUSED, packages = setOf("target.app"), waitMs = 2000)
    private fun snapshot(stamp: Long, id: String = "$stamp") = ScreenSnapshot(
        capturedAt = 0, capturedNanos = stamp, durationNanos = 0, userId = 0, displayId = 0, generation = 1,
        windows = listOf(ScreenWindow(1, 0, 1, bounds = ScreenRect(0, 0, 100, 100))),
        nodes = listOf(ScreenNode(id, 1, 1, packageName = "target.app", focused = true, editable = true)))

    @Test fun activityMatchingRequiresThePackageAndPreservesOriginalNameRules() {
        fun matches(pkg: String?, actual: String?, expected: String) = ScreenToolInputTarget.matches(
            pkg?.let { AppInfoFocusedActivity(it, actual) }, "target.app", expected)
        assertTrue(matches("target.app", "target.app.Search", "target.app.Search"))
        assertTrue(matches("target.app", "target.app.Search\$Generated", "target.app.Search"))
        assertTrue(matches("target.app", "vendor.Search", "target.app.Search"))
        assertFalse(matches("other.app", "target.app.Search", "target.app.Search"))
        assertFalse(matches("target.app", "target.app.Home", "target.app.Search"))
        assertFalse(matches("target.app", null, "target.app.Search"))
        assertFalse(matches(null, null, ""))
        assertTrue(matches("target.app", null, ""))
    }

    @Test fun lateInitialReadCannotReplaceTheNewerEventSnapshot() = InputTargetSnapshots().use { source ->
        source.publish(snapshot(20)); source.publish(snapshot(10))
        assertEquals("20", source.await(target.copy(waitMs = 0), true, RunToken()) { true }.second.id)
    }

    @Test fun eventDuringActivityLookupSupersedesTheCopiedNodeWithoutAnotherEvent() = InputTargetSnapshots().use { source ->
        source.publish(snapshot(1))
        val checks = AtomicInteger()
        val result = source.await(target.copy(waitMs = 0), true, RunToken()) {
            if (checks.incrementAndGet() == 1) source.publish(snapshot(2))
            true
        }
        assertEquals("2", result.second.id); assertEquals(2, checks.get())
    }

    @Test fun wrongActivityWaitsForARealEventAndCancellationWakesTheWaiter() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            InputTargetSnapshots().use { source ->
                source.publish(snapshot(1))
                val checked = CountDownLatch(1); val checks = AtomicInteger()
                val result = executor.submit<Pair<ScreenSnapshot, ScreenNode>> {
                    source.await(target, true, RunToken()) { checked.countDown(); checks.incrementAndGet() > 1 }
                }
                assertTrue(checked.await(2, TimeUnit.SECONDS)); assertFalse(result.isDone)
                source.publish(snapshot(2))
                assertEquals("2", result.get(2, TimeUnit.SECONDS).second.id)
                assertEquals(2, checks.get())
            }
            InputTargetSnapshots().use { source ->
                source.publish(snapshot(1))
                val checked = CountDownLatch(1); val token = RunToken(); val checks = AtomicInteger()
                val result = executor.submit { source.await(target, true, token) { checks.incrementAndGet(); checked.countDown(); false } }
                assertTrue(checked.await(2, TimeUnit.SECONDS)); token.cancelled = true
                assertTrue(assertThrows(ExecutionException::class.java) { result.get(2, TimeUnit.SECONDS) }.cause is CancellationException)
                assertEquals(1, checks.get())
            }
        } finally { executor.shutdownNow() }
    }

    @Test fun closeDuringFocusLookupCannotPublishAnAcceptedNode() = InputTargetSnapshots().use { source ->
        source.publish(snapshot(1))
        assertThrows(IllegalStateException::class.java) {
            source.await(target, true, RunToken()) { source.close(); true }
        }
        Unit
    }

    @Test fun expiryDoesNotRepeatTheFocusLookup() = InputTargetSnapshots().use { source ->
        source.publish(snapshot(1)); val checks = AtomicInteger()
        assertThrows(InputTargetUnavailable::class.java) {
            source.await(target.copy(waitMs = 20), true, RunToken()) { checks.incrementAndGet(); false }
        }
        assertEquals(1, checks.get())
    }
    @Test fun continuousSupersedingEventsCannotExtendTheTargetBudgetForever() {
        var now=0L
        InputTargetSnapshots {now}.use { source ->
            source.publish(snapshot(1))
            val failure=assertThrows(InputTargetUnavailable::class.java) {
                source.awaitSelected(target.copy(waitMs=0),RunToken(),InputTargetGuard {true}) { value ->
                    now=TimeUnit.SECONDS.toNanos(4)
                    source.publish(snapshot(2))
                    value.nodes.single()
                }
            }
            assertTrue(failure.message.orEmpty().contains("未提交"))
        }
    }

}
