package com.hewei.hukori.runtime

import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.TimeScheduleState
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** A handle exists before registration, so a partially successful platform call remains cancellable. */
interface TimeRegistration : AutoCloseable { fun register() }
interface TimePlanStore {
    fun load(user: Int): TimeScheduleState
    fun save(user: Int, state: TimeScheduleState)
}
interface TimeSchedulerSession : AutoCloseable {
    fun post(task: () -> Unit): Boolean
    fun prepare()
    fun alarm(at: Long, callback: () -> Unit): TimeRegistration
    fun clockChanges(callback: () -> Unit): TimeRegistration
    fun wakeLease(): AutoCloseable
    fun awaitClosed(timeoutMs: Long): Boolean
    val alive: Boolean
}

/** One serial worker for all three civil-time providers; callbacks only admit bounded work.
 * Platform handles and the book are confined to that worker. Admission/owner retirement is immediate,
 * even while storage or a platform call is blocked. No control lock encloses a platform operation.
 */
class TimeSchedulerController(
    private val sessions: () -> TimeSchedulerSession,
    private val store: TimePlanStore,
    private val gate: GenerationGate,
    private val now: () -> Long,
    private val zone: () -> ZoneId,
    private val emit: (Int, TimeOccurrence, ZoneId, () -> Boolean) -> Boolean,
    private val problem: (String?) -> Unit,
    private val capacity: Int = 256,
) : AutoCloseable {
    private class Owner(val value: TimeOwner)
    private data class View(val user: Int, val owners: Map<Pair<String, String>, Owner>)
    private class Worker(val session: TimeSchedulerSession) {
        var queued = 0
        var cleanupQueued = false
        @Volatile var failed = false
        var failure: Throwable? = null
        var selected = -1
        var book: TimeSchedule? = null
        var applied: View? = null
        var prepared = false
        var clock: TimeRegistration? = null
        var alarm: TimeRegistration? = null
        var alarmAt: Long? = null
        var alarmClaimed: AtomicBoolean? = null
        var armedView: View? = null
        var serial = 0L
    }
    private val lock = Any()
    // Session construction has its own lock; it never prevents callback invalidation/close.
    private val creation = Any()
    private var worker: Worker? = null
    private var creating = false
    private val retiring = ArrayList<TimeSchedulerSession>()
    private var view = View(-1, emptyMap())
    private var closed = false
    private var faultEpoch = 0L
    private var minimumRevision = Long.MIN_VALUE
    val delivered = AtomicLong()
    val skipped = AtomicLong()
    val rejected = AtomicLong()
    val failures = AtomicLong()
    val lastLatenessMs = AtomicLong()
    val maxLatenessMs = AtomicLong()

    init { require(capacity > 0) }
    private fun report(message: String?) { runCatching { problem(message?.take(512)) } }
    private fun message(t: Throwable) = t.message ?: t.javaClass.simpleName

    /** Called with an immutable prepared-plan snapshot, not a lambda that reads a later plan. */
    fun replace(user: Int, owners: List<TimeOwner>, clockChanged: Boolean = false, sourceRevision: Long? = null) {
        require(user >= 0 && owners.map { it.key }.distinct().size == owners.size)
        val target = synchronized(lock) {
            if (closed || sourceRevision != null && sourceRevision < minimumRevision) return
            if (sourceRevision != null) minimumRevision = sourceRevision
            val previous = view
            View(user, owners.associate { value ->
                value.key to (previous.owners[value.key]?.takeIf {
                    previous.user == user && it.value.configuration == value.configuration
                } ?: Owner(value))
            }).also { view = it }
        }
        val current = obtainWorker() ?: return
        val recovery = current.failed
        enqueue(current) {
            // Concurrent callers may post in a different order. Only the published view can apply;
            // owner identities below retain the intervening disable/re-enable boundary.
            if (synchronized(lock) { view !== target }) return@enqueue
            if (current.failed && !recovery) return@enqueue
            if (current.failed) {
                if (!cleanup(current)) return@enqueue
                current.failed = false; current.failure = null; current.book = null
            }
            apply(current, target, clockChanged)
        }
    }

    /** Retire user/owner admission without deleting that user's durable schedules. */
    fun invalidate(minimumSourceRevision: Long? = null) {
        val current = synchronized(lock) {
            minimumSourceRevision?.let { minimumRevision = maxOf(minimumRevision, it) }
            view = View(-1, emptyMap()); faultEpoch++; worker
        }
        current?.let(::requestCleanup)
    }

    private fun obtainWorker(): Worker? = synchronized(creation) creationLock@ {
        synchronized(lock) { worker }?.let { return@creationLock it }
        val admitted = synchronized(lock) {
            if (closed || view.owners.isEmpty() || !gate.enter()) false else { creating = true; true }
        }
        if (!admitted) return@creationLock null
        try {
            val created = try { Worker(sessions()) } catch (t: Throwable) {
                failures.incrementAndGet(); report("时间线程创建失败：${message(t)}"); return@creationLock null
            }
            val accepted = synchronized(lock) {
                if (!closed && view.owners.isNotEmpty()) { worker = created; true }
                else { retiring.add(created.session); false }
            }
            if (accepted) created else {
                runCatching { created.session.close() }.onFailure { report("时间线程退出失败：${message(it)}") }
                null
            }
        } finally { synchronized(lock) { creating = false }; gate.leave() }
    }

    private fun enqueue(current: Worker, lease: AutoCloseable? = null, action: () -> Unit): Boolean {
        val admitted = synchronized(lock) {
            if (closed || worker !== current || current.queued >= capacity || !gate.enter()) false
            else { current.queued++; true }
        }
        if (!admitted) {
            runCatching { lease?.close() }
            if (synchronized(lock) { !closed && worker === current && current.queued >= capacity }) {
                rejected.incrementAndGet()
                suspendAdmission(current, IllegalStateException("时间任务队列已满"))
                requestCleanup(current)
            }
            return false
        }
        val posted = runCatching { current.session.post {
            try { if (!synchronized(lock) { closed }) action() }
            catch (t: Throwable) { fail(current, t) }
            finally {
                runCatching { lease?.close() }
                gate.leave()
                synchronized(lock) { current.queued-- }
                retireIfUnused(current)
            }
        } }.getOrDefault(false)
        if (!posted) {
            gate.leave(); synchronized(lock) { current.queued-- }
            runCatching { lease?.close() }
            suspendAdmission(current, IllegalStateException("时间线程未接受任务"))
            requestCleanup(current)
        }
        return posted
    }

    private fun apply(current: Worker, target: View, clockChanged: Boolean) {
        if (current.selected != target.user) {
            check(cleanup(current)) { "旧用户时间资源尚未释放" }
            current.selected = target.user; current.book = null; current.applied = null
        }
        if (synchronized(lock) { view !== target }) return
        val active = target.owners.isNotEmpty()
        if (active && !current.prepared) { current.session.prepare(); current.prepared = true }
        if (active && current.clock == null) {
            val registration = current.session.clockChanges {
                val snapshot = synchronized(lock) { view.takeIf { !closed && !current.failed && worker === current && it.owners.isNotEmpty() } }
                if (snapshot != null) enqueue(current) { if (!current.failed) apply(current, snapshot, true) }
            }
            current.clock = registration
            registration.register()
        }
        val loaded = if (current.book == null) store.load(target.user) else null
        val book = current.book ?: TimeSchedule(zone(), restored = requireNotNull(loaded)).also { current.book = it }
        // A removed/re-added owner must not reuse a live plan even if its configuration is equal.
        // On process recovery applied is null, so the compatible v1 durable plan is preserved.
        val previous = current.applied
        val retained = previous?.owners?.filter { (key, owner) -> target.owners[key] === owner }
        val retired = if (retained != null && retained.size != previous.owners.size)
            book.replace(retained.values.map { it.value }, now()) else false
        val changed = book.replace(target.owners.values.map { it.value }, now()) || retired
        if (clockChanged) book.rebase(now(), zone())
        current.applied = target
        if (changed || clockChanged || loaded?.plans?.isNotEmpty() == true) save(current)
        if (synchronized(lock) { view !== target }) return
        if (active) arm(current) else check(cleanup(current)) { "时间资源清理未完成" }
        report(null)
    }

    private fun save(current: Worker) {
        val book = requireNotNull(current.book)
        store.save(current.selected, book.snapshot())
        skipped.set(book.skipped())
    }

    private fun cancelAlarm(current: Worker): Boolean {
        current.serial++
        val handle = current.alarm ?: return true.also { current.alarmAt = null }
        return try { handle.close(); current.alarm = null; current.alarmAt = null; current.armedView = null; true }
        catch (t: Throwable) { current.failure = t; report("取消时间闹钟失败：${message(t)}"); false }
    }

    private fun arm(current: Worker) {
        val at = current.book?.nextAt
        if (current.alarmAt == at && current.alarm != null && current.alarmClaimed?.get() == false && current.armedView == current.applied) return
        check(cancelAlarm(current)) { "前一时间闹钟尚未取消" }
        if (at == null || synchronized(lock) { closed }) return
        val serial = current.serial
        val snapshot = requireNotNull(current.applied)
        val epoch = synchronized(lock) { faultEpoch }
        val alarmZone = zone()
        val claimed = AtomicBoolean()
        val registration = current.session.alarm(at) {
            // No storage, rule parsing or actions in the platform callback. A short bounded lease
            // bridges AlarmManager's listener completion and the queued durable consumption.
            if (claimed.compareAndSet(false, true) && synchronized(lock) {
                !closed && worker === current && !current.failed && view.user == snapshot.user && faultEpoch == epoch
            }) {
                try {
                    val actual = now()
                    val lease = current.session.wakeLease()
                    enqueue(current, lease) { fire(current, serial, at, actual, snapshot, alarmZone, epoch) }
                } catch (t: Throwable) { suspendAdmission(current, t); requestCleanup(current) }
            }
        }
        current.alarm = registration; current.alarmAt = at; current.armedView = snapshot; current.alarmClaimed = claimed
        registration.register()
    }

    private fun fire(current: Worker, serial: Long, at: Long, actual: Long, snapshot: View, alarmZone: ZoneId, epoch: Long) {
        if (serial != current.serial || current.failed || synchronized(lock) { closed || faultEpoch != epoch }) return
        current.alarm = null; current.alarmAt = null
        if (current.selected != snapshot.user || synchronized(lock) { view.user != snapshot.user }) return
        val occurrences = requireNotNull(current.book).fire(at, actual)
        save(current) // If this throws, none of the occurrences may be delivered.
        val rearmError = runCatching { arm(current) }.exceptionOrNull()
        var deliveryError: Throwable? = null
        occurrences.forEach { occurrence ->
            val stillOwned = { synchronized(lock) {
                !closed && faultEpoch == epoch && view.user == snapshot.user &&
                    view.owners[occurrence.owner.key] === snapshot.owners[occurrence.owner.key]
            } }
            if (stillOwned()) try {
                val late = (actual - at).coerceAtLeast(0)
                lastLatenessMs.set(late); maxLatenessMs.accumulateAndGet(late, ::maxOf)
                if (emit(snapshot.user, occurrence, alarmZone, stillOwned)) delivered.incrementAndGet()
            } catch (t: Throwable) { failures.incrementAndGet(); deliveryError = t }
        }
        // Future registration failure must not discard already committed, still-owned occurrences.
        if (rearmError != null) fail(current, rearmError)
        else deliveryError?.let { report("时间事件交付失败：${message(it)}") }
    }

    private fun suspendAdmission(current: Worker, t: Throwable) {
        synchronized(lock) { current.failed = true; current.failure = t; faultEpoch++ }
        failures.incrementAndGet(); report("时间调度不可用：${message(t)}")
    }
    private fun fail(current: Worker, t: Throwable) {
        suspendAdmission(current, t)
        current.book = null // Resume from the durable state, never from a failed in-memory commit.
        cleanup(current)
    }
    private fun cleanup(current: Worker): Boolean {
        var ok = cancelAlarm(current)
        current.clock?.let { registration ->
            try { registration.close(); current.clock = null }
            catch (t: Throwable) { ok = false; current.failure = t; report("注销时间广播失败：${message(t)}") }
        }
        return ok
    }
    private fun requestCleanup(current: Worker) {
        val post = synchronized(lock) {
            if (worker !== current || current.cleanupQueued) false else { current.cleanupQueued = true; true }
        }
        if (!post) return
        val accepted = runCatching { current.session.post {
            try {
                // A newer published plan may have recovered/switched users before this task ran.
                if (synchronized(lock) { closed || current.failed || view.owners.isEmpty() }) cleanup(current)
            } catch (t: Throwable) { suspendAdmission(current, t) }
            finally { synchronized(lock) { current.cleanupQueued = false }; retireIfUnused(current) }
        } }.getOrDefault(false)
        if (!accepted) { synchronized(lock) { current.cleanupQueued = false }; report("时间清理线程未接受任务") }
    }
    private fun retireIfUnused(current: Worker) {
        val retire = synchronized(lock) {
            if (worker !== current || current.queued != 0 || current.cleanupQueued ||
                current.alarm != null || current.clock != null || !(closed || current.failed || view.owners.isEmpty())) false
            else { worker = null; retiring.removeAll { !it.alive }; retiring.add(current.session); true }
        }
        if (retire) {
            current.book = null; current.applied = null
            runCatching { current.session.close() }.onFailure { report("时间线程退出失败：${message(it)}") }
        }
    }
    fun isIdle(): Boolean = synchronized(lock) {
        retiring.removeAll { !it.alive }
        !creating && worker?.let { it.queued == 0 && !it.cleanupQueued && !it.failed && it.failure == null } != false && retiring.isEmpty()
    }
    fun pending(): Int = synchronized(lock) { worker?.queued ?: 0 }
    fun resources(): Int = synchronized(lock) { if (worker == null) 0 else 1 }
    override fun close() {
        val current = synchronized(lock) { closed = true; view = View(-1, emptyMap()); faultEpoch++; worker }
        current?.let(::requestCleanup)
        val all = synchronized(lock) { (retiring + listOfNotNull(current?.session)).distinct() }
        all.forEach { check(it.awaitClosed(2000)) { "时间调度线程或清理尚未退出" } }
        synchronized(lock) {
            retiring.removeAll { !it.alive }
            check(!creating && worker == null && retiring.isEmpty()) { "时间资源清理未完成：${worker?.failure?.let(::message)}" }
        }
    }
}
