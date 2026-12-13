package com.hewei.hukori.hook

import android.content.Context
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.JsonPrimitive
import java.lang.reflect.Method
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** Waits borrow the existing connectivity readers and device observation points. Only live
 * subscriptions own extra sources; one preparation/cleanup pool retires its idle threads. */
internal class SystemConditionObservations(private val context: Context, private val loader: ClassLoader,
    private val user: () -> Int, private val connectivity: ConnectivitySources, private val events: WaitEventSubscriptions,
    private val bus: WaitStateBus, private val panel: SystemPanelObserver,
    private val install: (Method, String, SystemEventSources.Observer) -> AutoCloseable) : ConditionObservationPort, AutoCloseable {
    private val pool = WaitSourcePool { android.util.Log.e("HukoriWait", "Wait source cleanup retained", it) }
    private val leases = java.util.concurrent.ConcurrentHashMap.newKeySet<OwnedLease>()
    private val gate = Any()
    private var closed = false
    private fun dispatch(work: () -> Unit) = pool.dispatch(work)
    override fun supports(provider: String) = provider in ConnectivityCapabilities.conditions || provider in StateConditions.providers - StateConditions.temporal
    override fun dependencyKey(request: WaitObservationRequest): Any {
        val packages = request.conditions.filter { it.provider == StateConditions.APP }.map { SystemControls.resolve(it, request.references).text("packageName") }
        val eventText = Wire.json.encodeToString(kotlinx.serialization.builtins.ListSerializer(TriggerInstance.serializer()), request.wakeEvents + request.quitEvents)
        val inputs = InputReferences.observedDependencies(eventText, request.references).map { (kind, name) -> Triple(kind, name, InputReferences.render(request.references.get(kind, name)?.value)) }
        return packages to inputs
    }
    private inner class OwnedLease : WaitObservationLease {
        override val initial = CompletableFuture<WaitUpdate>()
        private val gate = Any()
        private var ended = false
        val readToken = RunToken()
        private val resources = ArrayList<AutoCloseable>()
        fun own(value: AutoCloseable) {
            val close = synchronized(gate) { if (ended) true else { resources += value; false } }
            if (close) value.close()
        }
        fun active() = synchronized(gate) { !ended }
        override fun close() {
            val all = synchronized(gate) { if (ended && resources.isEmpty()) return; ended = true; resources.toList().asReversed() }
            readToken.cancelled = true
            initial.cancel(false)
            val failed = ArrayList<AutoCloseable>()
            var failure: Throwable? = null
            all.forEach { resource -> try { resource.close() } catch (t: Throwable) {
                failed += resource; if (failure == null) failure = t else failure!!.addSuppressed(t)
            } }
            synchronized(gate) { resources.clear(); resources.addAll(failed.asReversed()) }
            if (failed.isEmpty()) leases -= this
            failure?.let { throw it }
        }
    }
    override fun subscribe(request: WaitObservationRequest, publish: (WaitUpdate) -> Unit): WaitObservationLease {
        check(request.user == user().toLong()) { "等待用户作用域已失效" }
        val lease = OwnedLease()
        synchronized(gate) { check(!closed); leases += lease }
        fun emit(update: WaitUpdate) { if (lease.active()) publish(update) }
        val seeds = LinkedHashMap<String, CompletableFuture<ObservedCondition>>()
        val prerequisites = ArrayList<CompletableFuture<*>>()
        val deviceDependencies = LinkedHashSet<String>()
        val readers = ArrayList<() -> Unit>()
        try {
            request.conditions.filter { it.provider in ConnectivityCapabilities.conditions }.groupBy {
                ConnectivityCapabilities.resolve(it, request.references).sampleKey
            }.values.forEach { nodes ->
                val plan = ConnectivityCapabilities.resolve(nodes.first(), request.references)
                val access = connectivity.acquire(plan, request.user.toInt()); lease.own(access)
                val initial = CompletableFuture<ObservedCondition>()
                nodes.forEach { seeds[it.id] = initial }
                val pending = ArrayList<ConnectivitySnapshot>()
                var initialized = false
                var last: ConnectivitySnapshot? = null
                fun sample(value: ConnectivitySnapshot) = ObservedCondition { node, input -> ConnectivityPredicate(ConnectivityCapabilities.resolve(node, input)).matches(value) }
                lease.own(access.observeState { state ->
                    if (!lease.active()) return@observeState
                    state.failure?.let { initial.completeExceptionally(it); emit(WaitUpdate(failure = it)); return@observeState }
                    val value = state.snapshot
                    if (value != null && value != last) { last = value; pending += value }
                    if (!state.ready) {
                        if (pending.size > 128) { val error = CapabilityUnavailable("连接初始化事件超过预算"); initial.completeExceptionally(error); emit(WaitUpdate(failure = error)) }
                        return@observeState
                    }
                    if (!initialized && pending.isNotEmpty()) { initial.complete(sample(pending.removeAt(0))); initialized = true }
                    if (initialized) { pending.forEach { item -> emit(WaitUpdate(samples = nodes.associate { it.id to sample(item) }, revision = state.revision)) }; pending.clear() }
                })
            }
            val groups = request.conditions.filter { it.provider !in ConnectivityCapabilities.conditions }.groupBy { node ->
                when (node.provider) {
                    StateConditions.BATTERY_LEVEL, StateConditions.CHARGING -> "battery"
                    StateConditions.IME -> "ime"
                    StateConditions.CALL -> "calls"
                    StateConditions.SCREEN_ON -> "screen"
                    StateConditions.APP -> "app:${SystemControls.resolve(node, request.references).text("packageName")}"
                    else -> error("没有自动状态来源：${node.provider}")
                }
            }
            groups.forEach { (kind, nodes) ->
                val key = WaitStateBus.key(request.user, kind)
                val observed = bus.subscribe(key, { error -> emit(WaitUpdate(failure = error)) }) { sample ->
                    emit(WaitUpdate(samples = nodes.associate { it.id to sample }))
                }
                lease.own(observed); nodes.forEach { seeds[it.id] = observed.initial }
                when (kind) {
                    "battery", "ime" -> {
                        deviceDependencies += if (kind == "battery") DeviceTriggers.BATTERY_LEVEL else DeviceTriggers.IME
                        readers += {
                            val access = SystemControlAccess(loader)
                            val binding = if (kind == "battery") StateConditionBindings.battery(context, access) else StateConditionBindings.ime(access, request.user.toInt())
                            binding.use {
                                val node = nodes.first(); val plan = SystemControls.resolve(node, request.references)
                                val value = binding.read(plan, lease.readToken)
                                bus.seed(key, if (kind == "battery") ObservedCondition { actual, input -> (value as StateConditionRuntime.Battery).matches(SystemControls.resolve(actual, input)) }
                                    else ObservedCondition { actual, input -> SystemControls.resolve(actual, input).state(value as Boolean) })
                            }
                        }
                    }
                    "screen" -> {
                        val (ready, owner) = pool.acquire(key) { source -> source.own(panel.observeMode { mode ->
                            if (!source.active) return@observeMode
                            val on = mode?.let(ScreenObservations::illuminated)
                            if (on == null) bus.fail(key, CapabilityUnavailable("主屏状态未知"))
                            else bus.publish(key, ObservedCondition { node, input -> SystemControls.resolve(node, input).state(on) })
                        }) }
                        lease.own(owner); prerequisites += ready
                    }
                    "calls" -> {
                        val (ready, owner) = pool.acquire(key) { source -> SystemWaitCalls(context, loader, request.user.toInt(), { work -> dispatch(work) }) { result ->
                            if (!source.active) return@SystemWaitCalls
                            result.fold({ value -> bus.publish(key, ObservedCondition { node, input -> SystemControls.resolve(node, input).state(value) }) },
                                { error -> bus.fail(key, error) })
                        }.also { source.own(it); it.start() } }
                        lease.own(owner); prerequisites += ready
                    }
                    else -> {
                        val (ready, owner) = pool.acquire(WaitStateBus.key(request.user, "applications")) { source ->
                            SystemWaitApplications(context, loader, request.user.toInt(), bus, install, { source.active }).also { source.own(it); it.start() }
                        }
                        lease.own(owner); prerequisites += ready
                        readers += {
                            val binding = StateConditionBindings.application(context, SystemControlAccess(loader), request.user.toInt())
                            binding.use {
                                val plan = SystemControls.resolve(nodes.first(), request.references)
                                val value = binding.read(plan, lease.readToken) as Boolean
                                bus.seed(key, ObservedCondition { _, _ -> value })
                            }
                        }
                    }
                }
            }
            val dependencies = deviceDependencies.map { provider -> TriggerInstance(id = "hukori-wait-$provider", spec = TriggerSpec(provider)) }
            val eventRows = request.wakeEvents + request.quitEvents + dependencies
            if (eventRows.isNotEmpty()) {
                val eventLease = events.subscribe(request, eventRows) { update ->
                    if (update.failure != null || update.event?.triggerIds?.any { id -> (request.wakeEvents + request.quitEvents).any { it.id == id } } == true) emit(update)
                }
                lease.own(eventLease); prerequisites += eventLease.ready
            }
            CompletableFuture.allOf(*prerequisites.toTypedArray()).whenComplete { _, failure ->
                if (failure != null) lease.initial.completeExceptionally(failure)
                else if (lease.active()) try { dispatch {
                    try {
                        if (!lease.active()) return@dispatch
                        check(request.user == user().toLong())
                        readers.forEach { if (lease.active()) it() }
                        CompletableFuture.allOf(*seeds.values.toTypedArray()).whenComplete { _, seedFailure ->
                            if (seedFailure != null) lease.initial.completeExceptionally(seedFailure)
                            else lease.initial.complete(WaitUpdate(samples = seeds.mapValues { it.value.join() }))
                        }
                    } catch (t: Throwable) { lease.initial.completeExceptionally(t) }
                } } catch (t: Throwable) { lease.initial.completeExceptionally(t) }
            }
            return lease
        } catch (t: Throwable) { try { lease.close() } catch (cleanup: Throwable) { t.addSuppressed(cleanup) }; throw t }
    }
    fun reset() { bus.invalidate() }
    override fun close() {
        synchronized(gate) { closed = true }
        bus.invalidate()
        var failure: Throwable? = null
        leases.toList().forEach { try { it.close() } catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) } }
        pool.close()
        failure?.let { throw it }
    }
    fun awaitClosed(timeoutMs: Long): Boolean = pool.awaitClosed(timeoutMs) && leases.isEmpty()
}
