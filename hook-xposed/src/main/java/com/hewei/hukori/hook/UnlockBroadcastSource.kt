package com.hewei.hukori.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import com.hewei.hukori.model.*
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.runtime.HukoriUserContext
import com.hewei.hukori.runtime.OccurrenceQueue
import com.hewei.hukori.runtime.TriggerRouter
import kotlinx.serialization.json.*
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CountDownLatch

/** USER_PRESENT is shared by unlock subscriptions and authentication-counter reset interests. */
internal class UnlockBroadcastSource(private val context: Context, private val bootId: String,
    private val freshBoot: Boolean, private val user: () -> Int, private val interests: () -> TriggerRouter.Plan,
    private val emit: (TriggerEvent, Long) -> Unit, private val problem: (String, String?) -> Unit,
    private val refresh: () -> Unit, private val gate: GenerationGate,
    private val historyFile: File = File("/data/system/hukori/device/first-screen-unlock")) : AutoCloseable {
    private val session = java.util.UUID.randomUUID().toString()
    private val sequence = AtomicLong()
    private val lock = Any()
    private var history: FirstScreenUnlockGate? = null
    private var historyAttempted = false
    @Volatile private var owner: Owner? = null
    private val retired = ArrayList<Owner>()
    private var normal = false
    private var current = interests()
    private var errors = emptySet<String>()
    private val pending = ArrayList<Pair<TriggerEvent, TriggerRouter.Plan>>()
    private var timelyStartAvailable = freshBoot

    private inner class Owner(val userId: Int, @Volatile var plan: TriggerRouter.Plan) : AutoCloseable {
        @Volatile var active = true
        val inFlight = AtomicInteger()
        val prepared = CountDownLatch(1)
        val userContext = HukoriUserContext(context).forUser(userId)
        private var attempted = false
        private var registered = false
        private var unregistered = false
        val queue = OccurrenceQueue<Pair<Long, TriggerRouter.Plan>>(128) { (nanos, captured) ->
            val entered = gate.enter()
            try {
                prepared.await()
                if (entered && active) {
                    val first = try { history?.claim(userId) == true }
                        catch (failure: Throwable) {
                            history?.gap()
                            rows(captured).filter { ScreenTriggers.text(it.trigger.spec, "mode", "EVERY") == "FIRST_BOOT" }
                                .forEach { problem("${it.rule.id}:${it.trigger.id}", "首次解锁记录失败：${failure.javaClass.simpleName}") }
                            false
                        }
                    val event = TriggerEvent(id = "$session:${sequence.incrementAndGet()}", provider = ScreenTriggers.UNLOCK, userId = userId, capturedNanos = nanos,
                        values = mapOf("firstInBoot" to JsonPrimitive(first), "bootId" to JsonPrimitive(bootId)))
                    if (active) deliverOrBuffer(event, captured)
                }
            } catch (failure: Throwable) {
                history?.gap()
                problem(ScreenTriggers.UNLOCK, "解锁记录失败：${failure.javaClass.simpleName}")
            } finally {
                inFlight.decrementAndGet()
                if (entered) gate.leave()
                if (active && !countsAuthentication(captured) && rows(captured).all { ScreenTriggers.text(it.trigger.spec, "mode", "EVERY") == "FIRST_BOOT" })
                    refresh() // Only a FIRST_BOOT-only owner needs retirement after consumption.
            }
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!active || owner !== this@Owner || userId != user() || isInitialStickyBroadcast || intent?.action != Intent.ACTION_USER_PRESENT) return
                val captured = plan
                val nanos = System.nanoTime()
                // Counting must not wait behind persistent FIRST_BOOT history writes.
                if (countsAuthentication(captured)) deliverOrBuffer(TriggerEvent(
                    id = "$session:reset:${sequence.incrementAndGet()}", provider = ScreenTriggers.UNLOCK,
                    userId = userId, capturedNanos = nanos,
                    values = mapOf("authenticationResetOnly" to JsonPrimitive(true))), captured)
                inFlight.incrementAndGet()
                if (!queue.offer(nanos to captured)) {
                    inFlight.decrementAndGet()
                    history?.gap()
                    problem(ScreenTriggers.UNLOCK, "解锁采集队列已满，首次解锁历史不完整")
                }
            }
        }
        fun start() {
            attempted = true
            PlatformReceiverRegistration.register(userContext, receiver, IntentFilter(Intent.ACTION_USER_PRESENT), null, Handler(Looper.getMainLooper()))
            registered = true
        }
        override fun close() {
            active = false
            prepared.countDown()
            var failure: Throwable? = null
            if (!unregistered && attempted) try { userContext.unregisterReceiver(receiver); unregistered = true }
                catch (error: IllegalArgumentException) { if (registered) failure = error else unregistered = true }
                catch (error: Throwable) { failure = error }
            queue.close()
            if (!queue.awaitClosed(2000)) {
                val error = IllegalStateException("解锁记录工作尚未退出")
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
            failure?.let { throw it }
        }
    }
    private fun rows(plan: TriggerRouter.Plan) = plan.byKey[ScreenTriggers.UNLOCK].orEmpty()
    private fun countsAuthentication(plan: TriggerRouter.Plan) = plan.byKey[Providers.AUTHENTICATION].orEmpty().any {
        it.trigger.spec.authentication.failureThreshold != null && "FAILURE" in it.trigger.spec.authentication.results
    }
    private fun publish(event: TriggerEvent, captured: TriggerRouter.Plan, selected: TriggerRouter.Plan) {
        if (event.userId != user()) return
        val old = rows(captured).associateBy { "${it.rule.id}:${it.trigger.id}" }
        val resetOnly = event.values["authenticationResetOnly"] == JsonPrimitive(true)
        val keys = if (resetOnly) emptyList() else rows(selected).filter { row -> old["${row.rule.id}:${row.trigger.id}"]?.let {
            it.rule == row.rule && it.trigger == row.trigger
        } == true }.map { JsonPrimitive("${it.rule.id}:${it.trigger.id}") }
        val capturedAuthentication = captured.byKey[Providers.AUTHENTICATION].orEmpty().map { it.authenticationKey }.toSet()
        val authentication = selected.byKey[Providers.AUTHENTICATION].orEmpty().filter {
            resetOnly && it.authenticationKey in capturedAuthentication && it.trigger.spec.authentication.failureThreshold != null
        }.map { JsonPrimitive(it.authenticationKey) }
        if (keys.isNotEmpty() || authentication.isNotEmpty()) emit(event.copy(values = event.values + mapOf(
            "eligibleSubscriptions" to JsonArray(keys), "authenticationSubscriptions" to JsonArray(authentication))), selected.revision)
    }
    private fun deliverOrBuffer(event: TriggerEvent, captured: TriggerRouter.Plan) {
        val selected = synchronized(lock) {
            if (!normal) {
                if (pending.size < 128) pending += event to captured
                else { history?.gap(); problem(ScreenTriggers.UNLOCK, "启动解锁事件缓冲已满") }
                null
            } else current
        }
        selected?.let { publish(event, captured, it) }
    }
    /** Called on the control worker, never from a boot-phase or broadcast callback. */
    fun update(plan: TriggerRouter.Plan = interests(), early: Boolean = false, beforeApps: () -> Boolean = { false }) {
        val buffered = synchronized(lock) {
            current = plan
            if (!early) normal = true
            if (normal) pending.toList().also { pending.clear() } else emptyList()
        }
        buffered.forEach { (event, captured) -> publish(event, captured, plan) }
        val rows = rows(plan)
        val old = owner
        if (old != null && old.userId != user()) stop()
        if (rows.isNotEmpty() && !historyAttempted) {
            historyAttempted = true
            history = runCatching { FirstScreenUnlockGate(historyFile, bootId,
                timelyStartAvailable && early && beforeApps()) }.getOrNull()
        }
        reportAvailability(rows)
        val needed = countsAuthentication(plan) || rows.any { ScreenTriggers.text(it.trigger.spec, "mode", "EVERY") != "FIRST_BOOT" } ||
            rows.isNotEmpty() && (history?.available(user()) == true && history?.consumed(user()) != true || (owner?.inFlight?.get() ?: 0) > 0)
        retryRetired()
        if (!needed) { stop(); timelyStartAvailable = false; return }
        owner?.let { it.plan = plan; return }
        if (retired.isNotEmpty()) { problem(ScreenTriggers.UNLOCK, "旧解锁来源尚未释放"); return }
        val next = Owner(user(), plan)
        owner = next
        var installed = false
        try {
            next.start()
            if (!early || !beforeApps()) history?.gap()
            timelyStartAvailable = false
            reportAvailability(rows)
            problem(ScreenTriggers.UNLOCK, null)
            installed = true
        } catch (failure: Throwable) {
            history?.gap(); stop()
            reportAvailability(rows)
            problem(ScreenTriggers.UNLOCK, "解锁广播注册失败：${failure.javaClass.simpleName}")
        } finally { next.prepared.countDown() }
        if (installed && !countsAuthentication(plan) && rows.all { ScreenTriggers.text(it.trigger.spec, "mode", "EVERY") == "FIRST_BOOT" } &&
            history?.available(user()) != true && next.inFlight.get() == 0) stop()
    }
    private fun reportAvailability(rows: List<TriggerRouter.Subscription>) {
        val failures = rows.filter { ScreenTriggers.text(it.trigger.spec, "mode", "EVERY") == "FIRST_BOOT" &&
            history?.available(user()) != true }.map { "${it.rule.id}:${it.trigger.id}" }.toSet()
        (errors - failures).forEach { problem(it, null) }
        failures.forEach { problem(it, "本次开机解锁观测不完整，首次解锁等待下次正常开机") }
        errors = failures
    }

    fun gap() { timelyStartAvailable = false; history?.gap() }
    fun idle() = owner?.inFlight?.get()?.let { it == 0 } != false && retired.isEmpty()
    private fun stop() {
        val old = owner ?: return
        owner = null
        history?.gap()
        try { old.close() } catch (_: Throwable) { retired += old }
    }
    private fun retryRetired() {
        val prior = retired.toList(); retired.clear()
        prior.forEach { old -> try { old.close() } catch (_: Throwable) { retired += old } }
    }
    fun userChanged() { stop(); gap(); synchronized(lock) { pending.clear() } }
    override fun close() {
        stop(); retryRetired()
        synchronized(lock) { pending.clear() }
        check(retired.isEmpty()) { "解锁来源尚未退出" }
    }
}
