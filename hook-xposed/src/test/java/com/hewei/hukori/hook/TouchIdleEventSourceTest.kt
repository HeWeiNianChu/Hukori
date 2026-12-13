package com.hewei.hukori.hook

import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.MotionEvent
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.TriggerRouter
import io.github.libxposed.api.XposedInterface
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],manifest=Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class TouchIdleEventSourceTest {
    private open class Direct : AbstractExecutorService() {
        private var stopped=false
        override fun execute(command:Runnable) { check(!stopped); command.run() }
        override fun shutdown() { stopped=true }
        override fun shutdownNow():MutableList<Runnable> { stopped=true;return mutableListOf() }
        override fun isShutdown()=stopped
        override fun isTerminated()=stopped
        override fun awaitTermination(timeout:Long,unit:TimeUnit)=stopped
    }
    private class Controlled : Direct() {
        val tasks=java.util.ArrayDeque<Runnable>()
        override fun execute(command:Runnable) { check(!isShutdown);tasks.add(command) }
        fun complete() { tasks.removeFirst().run() }
    }
    private class CountingHandler : Handler(Looper.getMainLooper()) {
        var enqueued = 0
        override fun sendMessageAtTime(message: Message, uptimeMillis: Long): Boolean {
            enqueued++
            return super.sendMessageAtTime(message, uptimeMillis)
        }
    }
    private class Platform : TouchIdlePlatform {
        override val handler=CountingHandler()
        private val displayGetter=HukoriTouchDisplayId()
        var screens=listOf(DeviceDisplay("physical:1","main",0,1,true,true))
        var hooks=0;var listeners=0;var reads=0;var displayReads=0;var closes=0;var failUnhook=false;var failStart=false
        lateinit var changed:()->Unit
        lateinit var failed:(Throwable)->Unit
        lateinit var capture:(MotionEvent)->Unit
        override fun displayId(event:MotionEvent):Int { displayReads++;return displayGetter.read(event) }
        override fun displays():List<DeviceDisplay> { reads++;return screens }
        override fun observeDisplays(changed:()->Unit):AutoCloseable { this.changed=changed;listeners++;return AutoCloseable { listeners-- } }
        override fun observeTouches(capture:(MotionEvent)->Unit,failed:(Throwable)->Unit):AutoCloseable {
            check(!failStart);this.capture=capture;this.failed=failed;hooks++;return AutoCloseable { check(!failUnhook); hooks-- }
        }
        override fun close() { closes++ }
        fun touch(action:Int=MotionEvent.ACTION_DOWN) { val now=SystemClock.uptimeMillis();val event=MotionEvent.obtain(now,now,action,0f,0f,0)
            event.source=4098;try { capture(event) } finally { event.recycle() } }
    }
    private class Fixture(worker:AbstractExecutorService=Direct()) {
        val platform=Platform();val gate=GenerationGate();val router=TriggerRouter();val events=ArrayList<TriggerEvent>();val errors=ArrayList<String?>()
        var user=0;var revision=0L;var admit=true
        val source=TouchIdleEventSource(platform,gate,{user},{user to router.plan},{event,_->events+=event;admit},{errors+=it},worker=worker)
        fun configure(duration:String="1") {
            val spec=TriggerSpec(provider=TouchIdleTriggers.ID,configuration=mapOf("duration" to JsonPrimitive(duration),"unit" to JsonPrimitive("SECONDS")))
            router.replace(listOf(RuleDefinition(id="rule",name="test",enabled=true,triggers=listOf(TriggerInstance(id="trigger",spec=spec)))),++revision)
        }
        fun start() { configure();source.start();shadowOf(Looper.getMainLooper()).idle() }
        fun advance(millis:Long) { shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(millis)) }
    }
    @Test fun sourceSchedulesOnceRearmsAndDoesNotReadDisplaysOnTouchOrDeadline() {
        val f=Fixture();f.start()
        try {
            f.advance(1000);assertEquals(1,f.events.size);assertEquals(JsonNull,f.events.single().values["lastTouchUptimeMillis"])
            f.advance(10000);assertEquals(1,f.events.size)
            f.platform.touch();f.advance(999);assertEquals(1,f.events.size);f.advance(1);assertEquals(2,f.events.size)
            assertEquals(1,f.platform.reads);assertEquals(1,f.platform.hooks);assertEquals(1,f.platform.listeners)
        } finally { f.source.close() }
        assertEquals(0,f.platform.hooks);assertEquals(0,f.platform.listeners);assertEquals(1,f.platform.closes)
        f.platform.touch();f.platform.changed();f.advance(10000);assertEquals(2,f.events.size)
        f.source.close();assertEquals(1,f.platform.closes)
    }
    @Test fun continuousMovesKeepTheExactLastTouchWithoutExtraQueuedWork() {
        val f=Fixture();f.start()
        try {
            f.advance(500)
            val initialPosts=f.platform.handler.enqueued
            repeat(480) { f.advance(1);f.platform.touch(MotionEvent.ACTION_MOVE) }
            val last=SystemClock.uptimeMillis()
            assertEquals(initialPosts,f.platform.handler.enqueued)
            f.advance(20) // The original deadline rechecks the latest touch once.
            assertTrue(f.events.isEmpty());assertEquals(initialPosts+1,f.platform.handler.enqueued)
            f.advance(979);assertTrue(f.events.isEmpty())
            f.advance(1)
            assertEquals(JsonPrimitive(last),f.events.single().values["lastTouchUptimeMillis"])
            assertEquals(JsonPrimitive(1000L),f.events.single().values["idleMillis"])
            val completePosts=f.platform.handler.enqueued
            f.advance(10_000);assertEquals(1,f.events.size)
            assertEquals(completePosts,f.platform.handler.enqueued)
        } finally { f.source.close() }
    }
    @Test fun primitiveUserSupplierStillRejectsTouchesUntilTheNewUserIsConfigured() {
        val f=Fixture();f.start()
        try {
            f.advance(500);f.user=1024;f.platform.touch()
            assertEquals(0,f.platform.displayReads)
            f.source.update();f.advance(1);f.platform.touch(MotionEvent.ACTION_CANCEL)
            f.advance(999);assertTrue(f.events.isEmpty());f.advance(1)
            assertEquals(1024,f.events.single().userId)
            assertEquals(JsonPrimitive(1000L),f.events.single().values["idleMillis"])
        } finally { f.source.close() }
    }
    @Test fun displayBurstsShareOneRefreshAndKeepTheExistingExactBaseline() {
        val f=Fixture();f.start()
        try {
            assertEquals(1,f.platform.reads) // Initial preparation is immediate.
            f.advance(500)
            val posts=f.platform.handler.enqueued
            repeat(200) { f.platform.changed() }
            assertEquals(1,f.platform.reads);assertEquals(posts+1,f.platform.handler.enqueued)
            f.advance(15);f.platform.changed();assertEquals(1,f.platform.reads)
            f.advance(1);assertEquals(2,f.platform.reads) // Later notices did not slide the window.
            f.advance(483);assertTrue(f.events.isEmpty());f.advance(1)
            assertEquals(JsonPrimitive(1000L),f.events.single().values["idleMillis"])
        } finally { f.source.close() }
    }
    @Test fun displayChangeAtTheThresholdPausesImmediatelyAndCloseCancelsDeferredRefresh() {
        val f=Fixture();f.start()
        try {
            f.advance(990)
            f.platform.screens=f.platform.screens.map { it.copy(id="physical:9",physicalId=9) }
            f.platform.changed();f.advance(10);assertTrue(f.events.isEmpty())
            f.advance(6);assertEquals(2,f.platform.reads)
            f.advance(999);assertTrue(f.events.isEmpty());f.advance(1);assertEquals(1,f.events.size)
            f.platform.changed();f.source.close();f.advance(1000)
            assertEquals(2,f.platform.reads);assertEquals(1,f.events.size)
        } finally { f.source.close() }
    }
    @Test fun unrelatedPlanUpdateRetainsBaselineButChangedConfigAndObservationGapResetIt() {
        val f=Fixture();f.start()
        try {
            f.advance(500);f.configure();f.source.update();f.advance(500);assertEquals(1,f.events.size)
            f.configure("2");f.source.update();f.advance(1000);assertEquals(1,f.events.size)
            f.gate.pause();f.source.observationGap();f.advance(4000);assertEquals(1,f.events.size)
            f.gate.resume();f.source.resume();f.advance(1999);assertEquals(1,f.events.size);f.advance(1);assertEquals(2,f.events.size)
            f.user=10;f.source.update();f.advance(2000);assertEquals(10,f.events.last().userId)
        } finally { f.source.close() }
    }
    @Test fun topologyChangesPreserveUnchangedMappingAndQueueOverflowIsVisibleWithoutRetry() {
        val f=Fixture();f.start()
        try {
            f.advance(500);f.platform.screens=f.platform.screens.map { it.copy(systemState=1) };f.platform.changed()
            f.admit=false;f.advance(500);assertEquals(1,f.events.size);assertTrue(f.errors.last()!!.contains("队列已满"))
            f.advance(10000);assertEquals(1,f.events.size);assertEquals(2,f.platform.reads)
        } finally { f.source.close() }
    }
    @Test fun queuedOccurrenceIsRejectedAfterObservationGapOrClose() {
        val f=Fixture();f.start()
        try {
            f.advance(1000);val event=f.events.single();assertTrue(f.source.accepts(event))
            f.source.observationGap();assertFalse(f.source.accepts(event))
            f.source.resume();f.advance(1);assertFalse(f.source.accepts(event))
            f.advance(999);assertTrue(f.source.accepts(f.events.last()))
        } finally { f.source.close() }
        assertFalse(f.source.accepts(f.events.last()))
    }
    @Test fun sourcePreparedWhileGenerationIsPausedStartsOnlyAfterResume() {
        val platform=Platform();val gate=GenerationGate().apply { pause() };val router=TriggerRouter()
        val events=ArrayList<TriggerEvent>()
        val spec=TriggerSpec(TouchIdleTriggers.ID,configuration=mapOf("duration" to JsonPrimitive("1"),"unit" to JsonPrimitive("SECONDS")))
        router.replace(listOf(RuleDefinition(enabled=true,triggers=listOf(TriggerInstance(spec=spec)))),1)
        val source=TouchIdleEventSource(platform,gate,{0},{0 to router.plan},{event,_->events.add(event)},{},worker=Direct())
        try {
            source.start();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
            assertTrue(events.isEmpty());assertEquals(0,platform.reads)
            gate.resume();source.resume();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(999));assertTrue(events.isEmpty())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1));assertEquals(1,events.size)
        } finally { source.close() }
    }
    @Test fun captureFailureStaysUnavailableAcrossUnrelatedPlanUpdates() {
        val f=Fixture();f.start()
        try {
            f.advance(1000);val queued=f.events.single();assertTrue(f.source.accepts(queued))
            f.platform.failed(IllegalStateException("broken source"));assertFalse(f.source.accepts(queued))
            f.source.resume();f.platform.touch() // Resume races the queued failure diagnosis.
            assertEquals(0,f.platform.displayReads);assertFalse(f.source.accepts(queued));f.advance(1)
            val message=f.errors.last();assertTrue(message!!.contains("broken source"))
            f.configure();f.source.update();f.advance(5000)
            assertEquals(message,f.errors.last());assertEquals(1,f.events.size)
        } finally { f.source.close() }
    }
    @Test fun captureFailureCancelsQueuedRefreshAndRejectsAnInFlightTopologyResult() {
        val queued=Fixture();queued.start()
        try {
            queued.platform.changed();queued.platform.failed(IllegalStateException("capture queued"))
            queued.advance(1000)
            assertEquals(1,queued.platform.reads);assertTrue(queued.events.isEmpty())
            assertTrue(queued.errors.last()!!.contains("capture queued"))
        } finally { queued.source.close() }
        val worker=Controlled();val running=Fixture(worker);running.start()
        try {
            running.platform.changed() // Invalidates the in-flight result; must not start a follow-up after failure.
            running.platform.failed(IllegalStateException("capture running"));running.advance(1)
            worker.complete();running.advance(1000)
            assertTrue(worker.tasks.isEmpty());assertTrue(running.events.isEmpty())
            assertTrue(running.errors.last()!!.contains("capture running"))
        } finally { running.source.close() }
    }
    @Test fun staleTopologyResultCannotStartCountdownAndCloseRejectsLateWorkerResults() {
        val worker=Controlled();val f=Fixture(worker);f.start()
        assertEquals(1,worker.tasks.size)
        f.platform.changed();f.advance(5000);assertTrue(f.events.isEmpty())
        worker.complete();f.advance(1);assertEquals(1,worker.tasks.size)
        worker.complete();f.advance(999);assertTrue(f.events.isEmpty());f.advance(1);assertEquals(1,f.events.size)
        f.platform.changed();f.advance(16);assertEquals(1,worker.tasks.size)
        // Simulate a worker which has returned but whose delivery is still queued on UiThread.
        worker.complete();f.source.close();f.advance(5000)
        assertEquals(1,f.events.size);assertEquals(0,f.platform.hooks);assertEquals(0,f.platform.listeners)
    }
    @Test fun partialStartAndFailedUnhookKeepCleanupOwnership() {
        val partial=Fixture();partial.configure();partial.platform.failStart=true
        assertThrows(IllegalStateException::class.java) { partial.source.start() };partial.source.close()
        assertEquals(0,partial.platform.listeners);assertEquals(1,partial.platform.closes)
        val f=Fixture();f.start();f.platform.failUnhook=true
        assertThrows(IllegalStateException::class.java) { f.source.close() }
        assertEquals(1,f.platform.hooks);assertEquals(0,f.platform.closes);assertEquals(0,f.platform.listeners)
        f.platform.failUnhook=false;f.source.close();assertEquals(0,f.platform.hooks);assertEquals(1,f.platform.closes)
        f.advance(10000);assertTrue(f.events.isEmpty())
    }
    @Test fun hookReadsOnlyOneArgumentBeforeProceedAndPreservesOriginalException() {
        val gate=GenerationGate();val log=ArrayList<String>();val now=SystemClock.uptimeMillis()
        val event=MotionEvent.obtain(now,now,0,0f,0f,0)
        val original=IllegalArgumentException("original");var throwOriginal=false;var failCapture=false
        val hook=TouchIdleHookCallback(gate,{log+="observe";if(failCapture)error("capture")},{log+="capture-error"})
        val chain=Proxy.newProxyInstance(javaClass.classLoader,arrayOf(XposedInterface.Chain::class.java)) { _,method,_ ->
            when(method.name) { "getArg" -> event; "getArgs" -> error("array/list copy forbidden"); "proceed" -> { log+="original";if(throwOriginal)throw original; "result" };else -> error(method.name) }
        } as XposedInterface.Chain
        try {
            assertEquals("result",hook.intercept(chain));assertEquals(listOf("observe","original"),log);assertEquals(0L,gate.active)
            log.clear();failCapture=true;assertEquals("result",hook.intercept(chain));assertEquals(listOf("observe","capture-error","original"),log)
            throwOriginal=true;assertSame(original,assertThrows(IllegalArgumentException::class.java) { hook.intercept(chain) });assertEquals(0L,gate.active)
            log.clear();throwOriginal=false;gate.pause();assertEquals("result",hook.intercept(chain));assertEquals(listOf("original"),log)
        } finally { event.recycle() }
    }
}
