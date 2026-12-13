package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class SourceEventScopeTest {
    @Test fun ownershipIsFrozenBeforeReadingChangingSuppliers() {
        lateinit var scope: SourceEventScope
        var invalidate = false
        scope = SourceEventScope({ if (invalidate) scope.invalidate(); 0 }, { 10 }, { 50 })
        invalidate = true
        val captured = scope.capture()
        invalidate = false
        assertFalse(scope.owns(captured))
        assertTrue(scope.owns(scope.capture()))
    }

    @Test fun planReplacementBetweenEntranceAndReturnDoesNotRebindTheEvent() {
        var revision = 10L
        var now = 50L
        val scope = SourceEventScope({ 0 }, { revision }, { now })
        var captured: SourceEventScope.Stamp? = null
        val observer = scope.observer(object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any = "old snapshot"
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                assertEquals("old snapshot", state)
                captured = scope.activeOrCapture()
            }
        })
        val frame = observer.before(null, emptyArray())
        revision = 11; now = 100
        observer.after(null, emptyArray(), frame, null, null)
        val stamp = requireNotNull(captured)
        assertEquals(10, stamp.revision); assertEquals(50, stamp.nanos)
        assertTrue(scope.owns(stamp)) // Same source may update its baseline.
        assertFalse(scope.mayPublish(stamp)) // It must not run the newly enabled plan.
        assertEquals(11, scope.activeOrCapture().revision)
    }

    @Test fun queuedWorkCannotPublishAfterUserOrSourceChanges() {
        var user = 0
        val scope = SourceEventScope({ user }, { 10 }, { 50 })
        val captured = scope.capture()
        assertTrue(scope.mayPublish(captured))
        user = 10
        assertFalse(scope.owns(captured)); assertFalse(scope.mayPublish(captured))
        user = 0; scope.invalidate()
        assertFalse(scope.owns(captured)); assertTrue(scope.mayPublish(scope.capture()))
        val replacement = SourceEventScope({ 0 }, { 10 }, { 50 })
        assertFalse(replacement.owns(captured))
    }

    @Test fun replacedSourceCancelsInFlightStateInsteadOfApplyingItToTheNewSource() {
        val scope = SourceEventScope({ 0 }, { 10 })
        val resources = SourceResources()
        var delivered = 0; var cancelled = 0
        val observer = resources.observer(scope.observer(object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any = "captured"
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) { delivered++ }
            override fun cancelled(state: Any?) { assertEquals("captured", state); cancelled++ }
        }))
        val first = observer.before(null, emptyArray()); scope.invalidate()
        observer.after(null, emptyArray(), first, null, null)
        val second = observer.before(null, emptyArray()); resources.close()
        observer.after(null, emptyArray(), second, null, null)
        assertEquals(0, delivered); assertEquals(2, cancelled)
    }

    @Test fun nestedCallbacksRestoreTheOuterCaptureAndRemoveThreadLocalAfterReturn() {
        var revision = 1L
        val scope = SourceEventScope({ 0 }, { revision })
        val seen = ArrayList<Long>()
        val inner = scope.observer(object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                seen += scope.activeOrCapture().revision
            }
        })
        val outer = scope.observer(object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                seen += scope.activeOrCapture().revision
                val frame = inner.before(null, emptyArray())
                revision = 3
                inner.after(null, emptyArray(), frame, null, null)
                seen += scope.activeOrCapture().revision
            }
        })
        val frame = outer.before(null, emptyArray()); revision = 2
        outer.after(null, emptyArray(), frame, null, null)
        assertEquals(listOf(1L, 2L, 1L), seen)
        assertEquals(3, scope.activeOrCapture().revision)
    }

    @Test fun throwingCallbacksDoNotLeaveATimestampOnTheThread() {
        var revision = 1L
        val scope = SourceEventScope({ 0 }, { revision })
        val beforeFailure = scope.observer(object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any { revision = 2; error("capture failed") }
        })
        assertThrows(IllegalStateException::class.java) { beforeFailure.before(null, emptyArray()) }
        assertEquals(2, scope.activeOrCapture().revision)
        val afterFailure = scope.observer(object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                assertEquals(2, scope.activeOrCapture().revision)
                revision = 3; error("snapshot failed")
            }
        })
        val frame = afterFailure.before(null, emptyArray())
        assertThrows(IllegalStateException::class.java) { afterFailure.after(null, emptyArray(), frame, null, null) }
        assertEquals(3, scope.activeOrCapture().revision)
    }

    @Test fun sharedSettingOrBroadcastKeepsTheOriginalCaptureAcrossWorkQueues() {
        var revision = 8L
        val first = SourceEventScope({ 10 }, { revision }, { 999 })
        val stamp = first.capture().copy(revision = 7, nanos = 123)
        assertTrue(first.owns(stamp)); assertFalse(first.mayPublish(stamp))
        assertEquals(7, stamp.revision); assertEquals(123, stamp.nanos)
        revision = 9
        assertFalse(first.mayPublish(stamp))
        val replacement = SourceEventScope({ 10 }, { revision })
        assertFalse(replacement.owns(stamp))
    }
    @Test fun retainedProvidersKeepOwnershipWhileRemovedAndNewProvidersCannotBorrowOldCaptures() {
        var revision=1L;var user=0
        val scope=SourceEventScope({user},{revision})
        scope.select(setOf("battery","ime"))
        val before=scope.capture()
        revision++
        scope.select(setOf("battery","usb"))
        assertTrue(scope.owns(before,"battery"))
        assertFalse(scope.owns(before,"ime"));assertFalse(scope.owns(before,"usb"))
        scope.select(setOf("battery","ime"))
        assertFalse(scope.owns(before,"ime"))
        assertTrue(scope.owns(scope.capture(),"ime"))
        assertEquals(1L,before.revision)
        user=10;assertFalse(scope.owns(before,"battery"))
        user=0;scope.invalidate();assertFalse(scope.owns(before,"battery"))
    }

}
