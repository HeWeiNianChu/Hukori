package com.hewei.hukori.hook

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.TouchIdleTimeline
import com.hewei.hukori.runtime.TriggerRouter
import kotlinx.serialization.json.*
import java.util.concurrent.*
import java.util.function.IntSupplier
import java.util.function.LongSupplier

/** Subscription-owned source; only business deadlines and event-started topology coalescing. */
internal class TouchIdleEventSource(private val platform: TouchIdlePlatform,
    private val gate: GenerationGate, private val currentUser: IntSupplier, private val current: () -> Pair<Int, TriggerRouter.Plan>,
    private val emit: (TriggerEvent, Long) -> Boolean, private val problem: (String?) -> Unit,
    private val uptime: LongSupplier = LongSupplier(SystemClock::uptimeMillis),
    private val worker: ExecutorService = topologyWorker()) : AutoCloseable {
    private data class Configuration(val user: Int, val plan: TriggerRouter.Plan)
    private val handler = platform.handler
    private val timeline = TouchIdleTimeline()
    private val resources = SourceResources()
    private val posting = Any()
    companion object {
        private const val DISPLAY_COALESCE_MILLIS = 16L
        private fun topologyWorker(): ExecutorService = ThreadPoolExecutor(1,1,10,TimeUnit.SECONDS,ArrayBlockingQueue(1),
            { task -> Thread(task,"hukori-touch-topology").apply { isDaemon=true } }).apply { allowCoreThreadTimeOut(true) }
    }
    private val session = java.util.UUID.randomUUID().toString()
    private var sequence = 0L
    private val observationEpoch = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var closed = false
    @Volatile private var suspended = !gate.accepting
    @Volatile private var resetBaseline = suspended
    @Volatile private var requested: Configuration? = null
    private var configured: Configuration? = null
    private var refreshRevision = 0L
    private var refreshing = false
    private var refreshQueued = false
    private var topologyReady = false
    private var scheduled: Long? = null
    private var started = false
    @Volatile private var captureFailed = false
    private var platformClosed = false

    val isClosed: Boolean get() = closed
    fun start() {
        check(!started && !closed)
        resources.handles += platform.observeDisplays { guarded { refreshTopology(coalesce = true) } }
        resources.handles += platform.observeTouches(::touch, ::captureFailure)
        started = true
        update()
    }
    fun update() {
        val (user, plan) = current()
        synchronized(posting) {
            if(closed) return
            requested = Configuration(user, plan)
            handler.removeCallbacks(applyConfiguration)
            check(handler.post(applyConfiguration)) { "触摸计时线程已退出" }
        }
    }
    fun observationGap() { suspended = true; resetBaseline = true; observationEpoch.incrementAndGet(); post(Runnable { cancelDeadline() }) }
    fun resume() { suspended = false; update() }
    fun accepts(event: TriggerEvent): Boolean = !closed && !suspended && !resetBaseline && !captureFailed &&
        event.values["sourceEpoch"] == JsonPrimitive("$session:${observationEpoch.get()}")
    private fun post(task: Runnable): Boolean = synchronized(posting) { !closed && handler.post(task) }
    private fun guarded(task: () -> Unit) {
        if(closed) return
        try { task() } catch(failure: Throwable) { captureFailure(failure) }
    }
    private val applyConfiguration = Runnable { guarded {
        check(Looper.myLooper() == handler.looper)
        if(suspended || captureFailed) return@guarded
        val config = requested ?: return@guarded
        if(resetBaseline) { timeline.clear(); topologyReady = false; resetBaseline = false }
        configured = config
        val interests = config.plan.byKey[TouchIdleTriggers.ID].orEmpty().map { row ->
            TouchIdleTimeline.Interest(row.rule.id, row.trigger.id, TouchIdleTriggers.parse(row.trigger.spec), row.touchIdleKey)
        }
        timeline.configure(interests, config.user, uptime.asLong)
        if(!topologyReady) refreshTopology() else { reportAvailability(); schedule() }
    } }
    private fun touch(event: MotionEvent) {
        if(closed || suspended || captureFailed) return
        check(Looper.myLooper() == handler.looper) { "触摸分发线程与已核对契约不符" }
        val config = configured ?: return
        if(config.user != currentUser.asInt) return
        // Borrowed MotionEvent never escapes this call; no Binder, array copy or per-event job.
        val action = event.actionMasked
        val source = event.source
        if(source and 2 == 0 || action !in 0..6) return
        if(timeline.touch(platform.displayId(event), event.eventTime, uptime.asLong, source, action)) schedule()
    }
    private fun captureFailure(failure: Throwable) {
        if(closed || captureFailed) return
        // Publish failure before posting diagnostics: resume must not reopen a broken capture path.
        captureFailed = true; suspended = true; observationEpoch.incrementAndGet()
        post(Runnable {
            if(closed) return@Runnable
            timeline.topologyFailed(uptime.asLong); cancelDeadline()
            if(refreshQueued) { handler.removeCallbacks(refreshDisplay); refreshQueued = false }
            problem("触摸来源不可用：${failure.message ?: failure.javaClass.simpleName}")
        })
    }
    private val refreshDisplay = Runnable { guarded {
        refreshQueued = false
        if(!captureFailed && !refreshing) readTopology()
    } }
    private fun refreshTopology(coalesce: Boolean = false) {
        if(closed || captureFailed) return
        ++refreshRevision; timeline.pause(); cancelDeadline()
        if(refreshing) return
        if(coalesce) {
            // One event-started window. Do not slide it on subsequent notifications or poll.
            if(!refreshQueued) {
                check(handler.postDelayed(refreshDisplay, DISPLAY_COALESCE_MILLIS)) { "屏幕刷新无法入队" }
                refreshQueued = true
            }
        } else {
            if(refreshQueued) { handler.removeCallbacks(refreshDisplay); refreshQueued = false }
            readTopology()
        }
    }
    private fun readTopology() {
        refreshing = true
        val ticket = refreshRevision
        try {
            worker.execute {
                val result = runCatching { platform.displays() }
                post(Runnable { guarded {
                    refreshing = false
                    if(captureFailed) return@guarded
                    if(ticket != refreshRevision) { readTopology(); return@guarded }
                    result.fold({ displays ->
                        timeline.topology(displays, uptime.asLong); topologyReady = true; reportAvailability(); schedule()
                    }, { failure ->
                        topologyReady = false; timeline.topologyFailed(uptime.asLong); cancelDeadline()
                        problem("屏幕来源不可用：${failure.message ?: failure.javaClass.simpleName}")
                    })
                } })
            }
        } catch(failure: Throwable) { refreshing = false; throw failure }
    }
    private fun reportAvailability() {
        problem(if(timeline.unavailable.isEmpty()) null else "部分无操作触发器的目标屏幕离线或缺少唯一逻辑映射")
    }
    private fun cancelDeadline() {
        if(scheduled != null) { handler.removeCallbacks(deadline); scheduled = null }
    }
    private fun schedule() {
        val next = timeline.nextDeadline.takeUnless { closed || suspended || captureFailed }
        if(next == scheduled) return
        cancelDeadline()
        if(next != null) {
            check(handler.postAtTime(deadline, next)) { "触摸截止通知无法入队" }
            scheduled = next
        }
    }
    private val deadline = Runnable { guarded {
        scheduled = null
        if(suspended || resetBaseline || !gate.enter()) return@guarded
        val deliveryEpoch = "$session:${observationEpoch.get()}"
        try {
            val config = configured ?: return@guarded
            val (user, plan) = current()
            if(requested !== config || user != config.user || plan.revision != config.plan.revision) return@guarded
            timeline.due(uptime.asLong).forEach { occurrence ->
                val values = buildMap<String, JsonElement> {
                    put("ruleId", JsonPrimitive(occurrence.interest.ruleId)); put("triggerId", JsonPrimitive(occurrence.interest.triggerId))
                    put("configurationKey", JsonPrimitive(occurrence.interest.config.key))
                    put("subscriptionKey", JsonPrimitive(occurrence.interest.subscriptionKey))
                    put("sourceEpoch", JsonPrimitive(deliveryEpoch))
                    put("idleMillis", JsonPrimitive(occurrence.idle)); put("thresholdMillis", JsonPrimitive(occurrence.interest.config.thresholdMillis))
                    put("baselineUptimeMillis", JsonPrimitive(occurrence.baseline))
                    put("lastTouchUptimeMillis", occurrence.lastTouch?.let(::JsonPrimitive) ?: JsonNull)
                    put("displayIds", JsonArray(occurrence.displays.map(::JsonPrimitive)))
                }
                val event = TriggerEvent(id = "$session:${++sequence}", provider = TouchIdleTriggers.ID,
                    userId = config.user, capturedNanos = System.nanoTime(), values = values)
                if(!closed && !suspended && !emit(event, config.plan.revision)) problem("无操作事件队列已满，本次事件未交付")
            }
            schedule()
        } finally { gate.leave() }
    } }
    override fun close() {
        synchronized(posting) { closed = true; suspended = true; handler.removeCallbacksAndMessages(null) }
        var failure: Throwable? = null
        fun attempt(task: () -> Unit) { try { task() } catch(error: Throwable) {
            if(failure == null) failure = error else if(failure !== error) failure!!.addSuppressed(error)
        } }
        attempt { resources.close() }
        worker.shutdown()
        attempt { check(worker.awaitTermination(2, TimeUnit.SECONDS)) { "触摸屏幕读取尚未退出" } }
        fun clear() { timeline.clear(); configured = null; requested = null; scheduled = null; refreshQueued = false }
        attempt {
            if(Looper.myLooper() == handler.looper) clear() else {
                val done = CountDownLatch(1)
                check(handler.post { try { clear() } finally { done.countDown() } }) { "触摸计时线程已退出" }
                check(done.await(2, TimeUnit.SECONDS)) { "触摸计时退出尚未完成" }
            }
        }
        if(failure == null && !platformClosed) attempt { platform.close(); platformClosed = true }
        failure?.let { throw it }
    }
}
