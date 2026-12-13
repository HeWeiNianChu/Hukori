package com.hewei.hukori.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.BroadcastMode
import com.hewei.hukori.model.BroadcastTriggers
import com.hewei.hukori.model.Providers
import com.hewei.hukori.model.TriggerEvent
import com.hewei.hukori.runtime.BroadcastRoutingPlan
import com.hewei.hukori.runtime.HukoriUserContext
import com.hewei.hukori.runtime.TriggerRouter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.atomic.AtomicLong

/** One receiver Binder per selected user. Equal filters merge actions before platform registration. */
internal class RegisteredBroadcastSource(private val context: Context, private val user: () -> Int,
    private val interests: () -> TriggerRouter.Plan, private val emit: (TriggerEvent, Long) -> Unit,
    private val problem: (String, String?) -> Unit, private val gate: GenerationGate) : AutoCloseable {
    private val session = java.util.UUID.randomUUID().toString()
    private val sequence = AtomicLong()
    private val sourceKey = BroadcastTriggers.sourceKey(BroadcastMode.RECEIVER)
    private val users = HukoriUserContext(context)
    private val handler = Handler(Looper.getMainLooper()) // Borrowed; no source-owned thread.
    private val sentUid = BroadcastReceiver::class.java.methods.singleOrNull {
        it.name == "getSentFromUid" && it.parameterCount == 0 && it.returnType == Int::class.javaPrimitiveType
    }
    private val sentPackage = BroadcastReceiver::class.java.methods.singleOrNull {
        it.name == "getSentFromPackage" && it.parameterCount == 0 && it.returnType == String::class.java
    }
    @Volatile private var registration: Registration? = null
    private val retired = ArrayList<Registration>()
    private var reported = emptySet<String>()

    private data class MatchGroup(val filter: IntentFilter, val identified: JsonArray, val anonymous: JsonArray)
    private data class Snapshot(val revision: Long, val byAction: Map<String, List<MatchGroup>>,
        val filters: Map<BroadcastRoutingPlan.Filter, IntentFilter>, val extras: Map<String, Set<String>>)

    private inner class Registration(val userId: Int, val definitions: Map<BroadcastRoutingPlan.Filter, Set<String>>,
        @Volatile var snapshot: Snapshot) : AutoCloseable {
        val userContext = users.forUser(userId)
        @Volatile var active = true
        private var attempted = false
        private var registered = false
        private var closed = false
        @Volatile private var ready = false
        private val preparation = Any()
        private val pending = ArrayList<Pair<TriggerEvent, Long>>()
        private var preparationOverflow = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!gate.enter()) return
                try { receive(intent) }
                catch (failure: Throwable) { runCatching { problem(sourceKey, "普通广播采集失败：${failure.javaClass.simpleName}") } }
                finally { gate.leave() }
            }
            private fun receive(intent: Intent?) {
                if (!active || registration !== this@Registration || userId != user() || isInitialStickyBroadcast) return
                val value = intent ?: return
                val action = value.action ?: return
                val view = snapshot
                val groups = view.byAction[action] ?: return
                val now = System.nanoTime()
                // Package identity is opt-in on modern Android; Binder identity here is never a sender.
                val sender = runCatching { sentPackage?.invoke(this) as? String }.getOrNull()?.takeIf(String::isNotBlank)
                fun matching(group: MatchGroup): JsonArray? {
                    val keys = if (sender == null) group.anonymous else group.identified
                    return keys.takeIf { it.isNotEmpty() && group.filter.match(
                        action, value.type, value.scheme, value.data, value.categories, "Hukori") >= 0 }
                }
                // Most actions have one filter; both the subscription keys and filter are prepared once.
                val eligible = if (groups.size == 1) matching(groups[0]) ?: return
                else JsonArray(buildList { groups.forEach { matching(it)?.let(::addAll) } })
                if (eligible.isEmpty()) return
                val uid = runCatching { sentUid?.invoke(this) as? Int }.getOrNull()
                val capture = BroadcastPayload.capture(value, action, view.extras[action].orEmpty(), BroadcastMode.RECEIVER, uid, sender)
                if (!active || registration !== this@Registration) return
                publish(TriggerEvent(id = "$session:${sequence.incrementAndGet()}", provider = Providers.BROADCAST, userId = userId, capturedNanos = now,
                    values = capture.values + ("eligibleSubscriptions" to eligible),
                    truncated = capture.truncated), view.revision)
            }
        }
        private fun publish(event: TriggerEvent, revision: Long) {
            if (ready) {
                if (active && registration === this && userId == user()) emit(event, revision)
                return
            }
            // Only initialization takes this lock. Never retain the platform Intent/PendingResult.
            synchronized(preparation) {
                if (!active || registration !== this) return
                if (ready) emit(event, revision)
                else if (pending.size < 128) pending += event to revision
                else preparationOverflow = true
            }
        }
        fun start() {
            definitions.keys.forEach { filter ->
                attempted = true
                PlatformReceiverRegistration.register(userContext, receiver, snapshot.filters.getValue(filter), null, handler)
                registered = true
            }
            check(gate.enter()) { "广播来源已退出" }
            try {
                synchronized(preparation) {
                    check(!preparationOverflow) { "广播注册期间事件队列已满" }
                    // All filters are registered now. Publishing only enqueues bounded immutable events.
                    if (active && registration === this && userId == user()) {
                        pending.forEach { (event, revision) -> emit(event, revision) }
                        ready = true
                    }
                    pending.clear()
                }
            } finally { gate.leave() }
        }
        override fun close() {
            active = false
            synchronized(preparation) { pending.clear() }
            if (closed) return
            if (attempted) try { userContext.unregisterReceiver(receiver) }
                catch (failure: IllegalArgumentException) { if (registered) throw failure }
            closed = true
        }
    }

    fun update() {
        val view = interests()
        val errors = view.broadcasts.problems.toMutableMap()
        val rows = view.broadcasts.receiverRows.filter { row ->
            if (row.needsSender && sentPackage == null) {
                errors[row.key] = "当前平台未提供接收广播的发送方身份；此发送方筛选不可用"
                false
            } else true
        }
        (reported - errors.keys).forEach { problem(it, null) }
        errors.forEach { (key, value) -> problem(key, value) }
        reported = errors.keys.toSet()
        val definitions = rows.groupBy { it.filter }.mapValues { (_, values) -> values.flatMap { it.actions }.toSet() }
        val filters = definitions.mapValues { (filter, actions) ->
            IntentFilter().apply {
                actions.forEach(::addAction)
                filter.schemes.forEach(::addDataScheme)
                filter.categories.forEach(::addCategory)
            }
        }
        val byAction = rows.flatMap { row -> row.actions.map { it to row } }.groupBy({ it.first }, { it.second })
        val groups = byAction.mapValues { (_, values) ->
            values.groupBy { it.filter }.map { (definition, subscriptions) ->
                val identified = JsonArray(subscriptions.map { JsonPrimitive(it.key) })
                val anonymous = if (subscriptions.none { it.needsSender }) identified
                    else JsonArray(subscriptions.filterNot { it.needsSender }.map { JsonPrimitive(it.key) })
                MatchGroup(filters.getValue(definition), identified, anonymous)
            }
        }
        val snapshot = Snapshot(view.revision, groups, filters,
            byAction.mapValues { (_, values) -> values.flatMap { it.extras }.toSet() })
        retryRetired()
        val old = registration
        if (old != null && old.userId == user() && old.definitions == definitions) {
            old.snapshot = snapshot // Matcher/Extras-only updates never touch the platform registration.
            return
        }
        retire()
        if (rows.isEmpty()) { if (retired.isEmpty()) problem(sourceKey, null); return }
        if (retired.isNotEmpty()) { problem(sourceKey, "旧普通广播接收器尚未释放"); return }
        val next = Registration(user(), definitions, snapshot)
        registration = next
        try { next.start(); problem(sourceKey, null) }
        catch (failure: Throwable) {
            retire()
            problem(sourceKey, "普通广播注册失败：${failure.message ?: failure.javaClass.simpleName}")
        }
    }
    private fun retire() {
        val old = registration ?: return
        registration = null
        try { old.close() } catch (_: Throwable) { retired += old }
    }
    private fun retryRetired() {
        val pending = retired.toList()
        retired.clear()
        pending.forEach { old -> try { old.close() } catch (_: Throwable) { retired += old } }
    }
    override fun close() {
        retire()
        retryRetired()
        check(retired.isEmpty()) { "普通广播接收器注销未完成" }
    }
}
