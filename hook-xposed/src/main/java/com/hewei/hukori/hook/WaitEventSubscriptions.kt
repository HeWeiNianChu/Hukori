package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** Ephemeral routing rows only. They are never saved, prepared as commands, or run by RuleEngine. */
internal class WaitEventSubscriptions(private val user: () -> Int, private val refresh: () -> Unit) : AutoCloseable {
    private class Entry(val request: WaitObservationRequest, val rule: RuleDefinition,
        val originalIds: Map<String, String>, val publish: (WaitUpdate) -> Unit) {
        val ready = CompletableFuture<Unit>()
        val created = System.nanoTime()
        val failed = AtomicBoolean()
    }
    private val gate = Any()
    @Volatile private var entries = emptyMap<String, Entry>()
    // Normalization copies RuleDefinition. A private lifetime namespace recognizes both those
    // copies and queued rows after unsubscription without retaining an ever-growing tombstone set.
    private val namespace = "hukori.wait.${UUID.randomUUID()}."
    private var closed = false
    fun owns(rule: RuleDefinition): Boolean = rule.id.startsWith(namespace)
    fun rules(): List<RuleDefinition> = entries.values.map { it.rule }
    fun references(id: String, event: TriggerEvent): InputReferences.Source? = entries[id]?.request?.references?.let { parent ->
        val context = EventContextBindings.from(event)
        object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) = if (kind == InputReferences.Kind.CONTEXT) parent.names(kind) + context.keys else parent.names(kind)
            override fun get(kind: InputReferences.Kind, name: String) = if (kind == InputReferences.Kind.CONTEXT && name in context) InputReferences.Value(context[name]) else parent.get(kind, name)
        }
    }
    class Lease(val ready: CompletableFuture<Unit>, private val release: () -> Unit) : AutoCloseable {
        private val closed = AtomicBoolean()
        override fun close() { if (closed.compareAndSet(false, true)) release() }
    }
    fun subscribe(request: WaitObservationRequest, events: List<TriggerInstance>, publish: (WaitUpdate) -> Unit): Lease {
        require(events.isNotEmpty() && events.size <= 34) // 32 configured + battery/IME dependencies
        val id = "$namespace${UUID.randomUUID()}"
        val runtimeEvents = events.mapIndexed { index, event -> event.copy(id = "$id.$index") }
        val row = RuleDefinition(id = id, name = "直到条件满足", hook = null, automatic = true,
            enabled = true, triggers = runtimeEvents, actions = emptyList())
        val entry = Entry(request, row, runtimeEvents.mapIndexed { index, event -> event.id to events[index].id }.toMap(), publish)
        synchronized(gate) {
            check(!closed && request.user == user().toLong()) { "等待用户作用域已失效" }
            require(entries.size < 128) { "等待订阅超过 128 项" }
            entries = entries + (id to entry)
        }
        try { refresh() } catch (t: Throwable) { synchronized(gate) { entries = entries - id }; throw t }
        return Lease(entry.ready) {
            synchronized(gate) { entries = entries - id }
            entry.ready.cancel(false)
            refresh()
        }
    }
    private fun failure(entry: Entry, error: Throwable) {
        if (entry.failed.compareAndSet(false, true)) {
            entry.ready.completeExceptionally(error)
            entry.publish(WaitUpdate(failure = error))
        }
    }
    private fun errorKeys(entry: Entry): Set<String> = buildSet {
        add(entry.rule.id)
        entry.rule.triggerInstances().forEach { trigger ->
            add("${entry.rule.id}:${trigger.id}")
            add(trigger.spec.provider) // Shared transport failures still apply to every mode.
            if (trigger.spec.provider == Providers.BROADCAST) add(BroadcastTriggers.sourceKey(trigger.spec.broadcast.mode))
            when (trigger.spec.provider) {
                in KeyTriggers.ids -> { add(KeyTriggers.SOURCE_ERROR); add("keys.delivery") }
                in TimeTriggers.ids -> add("time")
                ScreenContent.WATCH -> add(ScreenContent.SUBSCRIPTION_ERROR)
                in ExternalTriggers.ids -> add("external")
            }
        }
    }
    fun prepared(errors: Map<String, String>, pendingRules: Set<String> = emptySet()) {
        entries.values.forEach { entry ->
            if (entry.request.user != user().toLong()) failure(entry, java.util.concurrent.CancellationException("等待用户作用域已失效"))
            else {
                val error = errorKeys(entry).firstNotNullOfOrNull { errors[it] }
                if (error != null) failure(entry, CapabilityUnavailable("等待事件来源不可用：$error"))
                else if (entry.rule.id !in pendingRules) entry.ready.complete(Unit)
            }
        }
    }
    fun problem(key: String, message: String) {
        entries.values.filter { key in errorKeys(it) }.forEach { failure(it, CapabilityUnavailable("等待事件来源不可用：$message")) }
    }
    fun unavailable(error: Throwable) { entries.values.forEach { failure(it,error) } }
    fun menuFailure(userId:Int, menuIds:Set<String>, message:String) {
        entries.values.filter { entry -> entry.request.user==userId.toLong() && entry.rule.triggerInstances().any {
            it.spec.provider==ExternalTriggers.MENU && ExternalTriggers.text(it.spec,"menuId") in menuIds
        } }.forEach { failure(it,CapabilityUnavailable("等待菜单来源不可用：$message")) }
    }
    /** A plan publication does not replace immutable, invocation-owned wait rows.
     * Filter before matching, so an old capture cannot evaluate or run a newly edited command. */
    fun dispatchCaptured(router: TriggerRouter, event: TriggerEvent, view: TriggerRouter.Plan) {
        if (event.userId != user()) return
        val eligible = entries.filterValues { entry -> !entry.failed.get() &&
            entry.request.user == event.userId.toLong() && event.capturedNanos >= entry.created }
        if (eligible.isEmpty()) return
        val rows = view.byKey.mapValues { (_, values) -> values.filter { it.rule.id in eligible } }
            .filterValues { it.isNotEmpty() }
        router.dispatch(event, view.copy(byKey = rows)) { rule, matched -> deliver(rule, matched) }
    }
    fun dropped(event: TriggerEvent, message: String) {
        entries.values.filter { entry -> entry.request.user == event.userId.toLong() && event.capturedNanos >= entry.created &&
            entry.rule.triggerInstances().any { trigger -> trigger.spec.provider == event.provider &&
                (event.provider != Providers.BROADCAST || trigger.spec.broadcast.mode == BroadcastTriggers.eventMode(event)) } }.forEach { failure(it, CapabilityUnavailable(message)) }
    }
    fun deliver(rule: RuleDefinition, event: TriggerEvent): Boolean {
        val entry = entries[rule.id] ?: return owns(rule)
        if (entry.failed.get()) return true
        if (event.userId.toLong() != entry.request.user || event.capturedNanos < entry.created) return true
        val normalized = event.copy(triggerIds = event.triggerIds.mapNotNull(entry.originalIds::get))
        val quit = entry.request.quitEvents.any { it.enabled && it.id in normalized.triggerIds }
        entry.publish(WaitUpdate(event = normalized, quit = quit))
        return true
    }
    fun reset() {
        val old = synchronized(gate) { entries.values.toList().also { entries = emptyMap() } }
        val error = java.util.concurrent.CancellationException("等待事件作用域已退出")
        old.forEach { failure(it, error) }
    }
    override fun close() { synchronized(gate) { closed = true }; reset() }
}
