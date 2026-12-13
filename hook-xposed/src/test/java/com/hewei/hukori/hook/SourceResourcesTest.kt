package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class SourceResourcesTest {
    @Test fun cancellationRejectsLateCallbacksIncludingNullBeforeState() {
        val source = SourceResources(); var calls = 0
        val observer = source.observer(object : SystemEventSources.Observer {
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) { calls++ }
        })
        val current = observer.before(null, emptyArray())
        observer.after(null, emptyArray(), current, null, null); assertEquals(1, calls)
        val pending = observer.before(null, emptyArray())
        source.close()
        observer.after(null, emptyArray(), pending, null, null)
        assertNull(observer.before(null, emptyArray())); assertEquals(1, calls)
    }
    @Test fun retiringAnInFlightSourceStillReleasesCallbackLocalState() {
        val source = SourceResources(); val local = ThreadLocal<String>()
        val observer = source.observer(object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any { local.set("owned"); return "captured" }
            override fun cancelled(state: Any?) { assertEquals("captured", state); local.remove() }
        })
        val state = observer.before(null, emptyArray()); source.close()
        observer.after(null, emptyArray(), state, null, null); assertNull(local.get())
    }
    @Test fun partialCleanupAttemptsEveryResourceAndRetriesOnlyFailedOwners() {
        val source = SourceResources(); val closed = ArrayList<Int>(); var fail = true
        source.handles += AutoCloseable { closed += 1 }
        source.handles += AutoCloseable { closed += 2; if (fail) error("unregister failed") }
        source.handles += AutoCloseable { closed += 3 }
        assertThrows(IllegalStateException::class.java) { source.close() }
        assertEquals(listOf(3, 2, 1), closed); assertEquals(1, source.handles.size)
        fail = false; source.close(); source.close()
        assertEquals(listOf(3, 2, 1, 2), closed); assertTrue(source.handles.isEmpty())
    }
    @Test fun retiringOneSourceDoesNotDisableAnother() {
        val first = SourceResources(); val second = SourceResources(); var calls = 0
        val observer = second.observer(object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any { calls++; return "state" }
        })
        first.close(); assertNotNull(observer.before(null, emptyArray())); assertEquals(1, calls)
        second.close(); assertNull(observer.before(null, emptyArray()))
    }
    @Test fun independentOwnerCleanupPreservesFailuresAndAlwaysFinishesTheList() {
        val calls = ArrayList<Int>()
        val first = IllegalStateException("timer cancellation")
        val second = IllegalArgumentException("listener cancellation")
        val failure = assertThrows(IllegalStateException::class.java) {
            SourceResources.closeAll(
                AutoCloseable { calls += 1; throw first },
                AutoCloseable { calls += 2; throw second },
                AutoCloseable { calls += 3 },
            )
        }
        assertSame(first, failure)
        assertEquals(listOf(1, 2, 3), calls)
        assertEquals(listOf(second), failure.suppressed.toList())
    }
    @Test fun aSharedFailureObjectDoesNotInterruptCleanupWithSelfSuppression() {
        val error = IllegalStateException("shared failure"); var finished = false
        assertSame(error, assertThrows(IllegalStateException::class.java) {
            SourceResources.closeAll(AutoCloseable { throw error }, AutoCloseable { throw error }, AutoCloseable { finished = true })
        })
        assertTrue(finished)
    }

}
