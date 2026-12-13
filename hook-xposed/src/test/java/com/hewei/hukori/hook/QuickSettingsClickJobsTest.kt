package com.hewei.hukori.hook

import kotlinx.coroutines.Job
import org.junit.Assert.*
import org.junit.Test

class QuickSettingsClickJobsTest {
    private val api = QuickSettingsClickJobs(SystemBarMembers(javaClass.classLoader!!))
    @Test fun immediateCompletionWaitsForRegistrationReturnAndNeverCancelsJob() {
        val job = Job().also { it.complete() }
        val observations = ArrayList<Boolean>(); lateinit var watch: QuickSettingsClickJobs.Watch
        watch = api.watch { observations += watch.completed }
        watch.attach(job)
        assertEquals(listOf(false, false, true), observations)
        assertTrue(watch.completed); assertNull(watch.outcome); assertNull(watch.failure)
        watch.close(); assertTrue(watch.released); assertTrue(job.isCompleted)
    }
    @Test fun disposeLiveObserverKeepsBorrowedParentAndChildRunning() {
        val parent = Job(); val child = Job(parent); var notices = 0
        assertSame(parent, api.parent(child))
        val watch = api.watch { notices++ }; watch.attach(child); assertEquals(1, notices)
        watch.close(); assertTrue(watch.released); assertTrue(parent.isActive); assertTrue(child.isActive)
        child.complete(); assertEquals(1, notices); parent.complete()
    }
    @Test fun throwingObserverIsRetainedAndNeverThrowsIntoTheOriginalJob() {
        val job = Job(); var calls = 0
        val error = IllegalStateException("observer failed")
        val watch = api.watch { if (++calls > 1) throw error }
        watch.attach(job); job.complete()
        assertTrue(job.isCompleted); assertSame(error, watch.failure); assertFalse(watch.completed)
        assertThrows(IllegalStateException::class.java) { watch.close() }; assertFalse(watch.released)
    }
    @Test fun closeDuringCallbackWaitsForItsBookkeepingExit() {
        val job = Job(); lateinit var watch: QuickSettingsClickJobs.Watch; var registered = false
        watch = api.watch {
            if (registered) {
                watch.close()
                if (!watch.completed) assertFalse(watch.released)
            }
        }
        watch.attach(job); registered = true; job.complete()
        assertTrue(watch.released); assertTrue(job.isCompleted)
    }
}
