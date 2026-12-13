package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ScreenshotObservationsTest {
    private class Timer(val callback: () -> Unit) { var cancelled = false }
    private class Fixture(capacity: Int = 128) {
        val timers = ArrayList<Timer>(); val events = ArrayList<Pair<TriggerEvent, Long>>(); var overflow = 0
        val source = ScreenshotObservations({ delay, callback ->
            assertEquals(120_000L, delay)
            val timer = Timer(callback); timers += timer; AutoCloseable { timer.cancelled = true }
        }, { event, revision -> events += event to revision }, { overflow++ }, capacity)
        init { source.update(0, 1, true) }
        fun capture(type: String = "FULL") = requireNotNull(source.capture(ScreenshotSnapshot("com.example", type, 0, 1080, 2400)))
        fun save(id: String, capture: ScreenshotCapture = capture(), uri: String = "content://media/$id") {
            source.exportCreated(id, capture); source.completed(id, ScreenshotSaved(uri, "$id.png", 123, true))
        }
    }
    @Test fun requestedDoesNotNeedOrInventAFileAndFailuresDoNotBecomeSaved() {
        val f = Fixture(); val capture = f.capture()
        f.source.requested(capture)
        f.source.exportCreated("failed", capture); f.source.completed("failed", null)
        f.source.exportCreated("unpublished", capture); f.source.completed("unpublished", ScreenshotSaved("content://media/2", "2.png", 1, false))
        assertEquals(1, f.events.size)
        assertEquals(JsonPrimitive("REQUESTED"), f.events.single().first.values["stage"])
        assertEquals(JsonNull, f.events.single().first.values["screenshotUri"])
        assertEquals(0, f.source.retained()); assertTrue(f.timers.all { it.cancelled })
    }
    @Test fun fullRegionLongAndConsecutiveSavesEachDeliverExactlyOnce() {
        val f = Fixture()
        listOf("FULL", "REGION", "LONG", "UNKNOWN").forEachIndexed { i, type -> f.save("request-$i", f.capture(type)) }
        f.source.completed("request-0", ScreenshotSaved("content://media/request-0", "again.png", 1, true))
        assertEquals(4, f.events.size)
        assertEquals(listOf("FULL", "REGION", "LONG", "UNKNOWN"), f.events.map { it.first.values.getValue("screenshotType").jsonPrimitive.content })
        assertEquals(4, f.events.map { it.first.id }.distinct().size)
        assertTrue(f.events.all { ScreenshotTriggers.validEvent(it.first) })
        assertEquals(0, f.source.retained())
    }
    @Test fun asyncWorkerKeepsOriginalApplicationAndCancellationRemovesIt() {
        val f = Fixture(); val worker = Any(); val capture = f.capture()
        f.source.workerCreated(worker, capture)
        assertEquals(capture, f.source.takeWorker(worker)); assertNull(f.source.takeWorker(worker))
        f.save("a", capture)
        assertEquals(JsonPrimitive("com.example"), f.events.single().first.values["packageName"])
        assertTrue(f.timers.all { it.cancelled })
    }
    @Test fun oldUsersAndDisableReenableRejectEveryLateStage() {
        val f = Fixture(); val old = f.capture(); f.source.exportCreated("old", old)
        f.source.update(0, 2, false); f.source.update(0, 2, true); f.source.requested(old); f.source.completed("old", ScreenshotSaved("content://media/old", "old", 1, true))
        f.source.exportCreated("resurrect", old); assertEquals(0, f.source.retained())
        val second = f.capture(); f.source.update(0, 2, false); f.source.update(0, 2, true); f.source.requested(second)
        f.source.update(10, 3, true); assertNull(f.source.capture(ScreenshotSnapshot(), 0)); f.source.requested(second)
        assertTrue(f.events.isEmpty()); assertTrue(f.timers.all { it.cancelled })
    }
    @Test fun timeoutIsOneShotAndCannotRemoveAReplacementRequest() {
        val f = Fixture(); f.source.exportCreated("id", f.capture()); val timeout = f.timers.single()
        timeout.callback(); assertEquals(0, f.source.retained()); assertEquals(1, f.timers.size)
        f.source.exportCreated("id", f.capture()); timeout.callback(); assertEquals(1, f.source.retained())
        f.source.completed("id", ScreenshotSaved("content://media/id", "id.png", 1, true))
        assertEquals(1, f.events.size); assertEquals(0, f.source.retained())
    }
    @Test fun duplicateConstructorsDoNotReplaceCaptureOrScheduleAnotherTimer() {
        val f = Fixture(); val original = f.capture("LONG")
        f.source.exportCreated("same", original); f.source.exportCreated("same", f.capture("FULL"))
        assertEquals(1, f.timers.size)
        f.source.completed("same", ScreenshotSaved("content://media/same", "same.png", 1, true))
        f.save("same", original, "content://media/same")
        assertEquals(1, f.events.size); assertEquals(JsonPrimitive("LONG"), f.events.single().first.values["screenshotType"])
    }
    @Test fun boundedOverflowAndCloseReleaseAllTaskTimers() {
        val f = Fixture(2); val worker = Any()
        f.source.workerCreated(worker, f.capture()); f.source.exportCreated("a", f.capture()); f.source.exportCreated("b", f.capture())
        assertEquals(2, f.source.retained()); assertEquals(1, f.overflow)
        f.source.close(); f.source.close(); assertEquals(0, f.source.retained()); assertTrue(f.timers.all { it.cancelled })
        f.timers.forEach { it.callback() }; assertTrue(f.events.isEmpty())
    }
    @Test fun sourceAdmissionAndCallbackCleanupUseTheActualOwnerAdapter() {
        val f = Fixture(); val resources = SourceResources()
        val observer = resources.observer(object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any = f.capture()
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) { f.source.requested(state as ScreenshotCapture) }
        })
        val pending = observer.before(null, emptyArray()); resources.close(); f.source.close()
        observer.after(null, emptyArray(), pending, null, null)
        assertTrue(f.events.isEmpty()); assertNull(observer.before(null, emptyArray()))
    }
    @Test fun unrelatedRulePublicationKeepsPendingSavesAndTheirCapturedRevision() {
        val f=Fixture();val capture=f.capture();val worker=Any()
        f.source.workerCreated(worker,capture)
        f.source.exportCreated("existing",capture)
        f.source.update(0,2,true)
        assertEquals(2,f.source.retained())
        assertTrue(f.timers.none { it.cancelled })
        assertEquals(capture,f.source.takeWorker(worker))
        f.source.completed("existing",ScreenshotSaved("content://media/existing","old.png",1,true))
        f.save("new")
        assertEquals(listOf(1L,2L),f.events.map { it.second })
        assertEquals(0,f.source.retained());assertTrue(f.timers.all { it.cancelled })
    }

}
