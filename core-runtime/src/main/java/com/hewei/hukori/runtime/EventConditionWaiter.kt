package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import java.time.Duration
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Execution-owned, bounded business snapshots. No periodic work and no sleeping worker. */
internal class EventConditionWaiter(private val host: RuntimeHost, private val clock: WaitClock,
    private val owner: String, private val id: String, private val token: RunToken,
    private val bindings: MutableMap<String, Any?>, private val idle: () -> Unit = {}, private val timeout: () -> Unit) {
    companion object { const val SAMPLES = "__hukori_condition_samples" }
    private class Message(val update: WaitUpdate, val source: String = "", val epoch: Long = 0,
        val wake: AutoCloseable = AutoCloseable { }) {
        fun discard() { update.cellLeases.values.forEach { runCatching { it.close() } }; wake.close() }
    }
    private val live = AtomicBoolean(true)
    private val failure = AtomicReference<Throwable?>()
    private val abortInitial = AtomicReference<((Throwable) -> Unit)?>()
    private val mailbox = Channel<Message>(128, onUndeliveredElement = { it.discard() })
    private val resources = ArrayList<AutoCloseable>()
    private val samples = LinkedHashMap<String, ObservedCondition>()
    private val cells = LinkedHashMap<ObservedCellKey, VariableRegistry.Cell?>()
    private val cellVersions = HashMap<ObservedCellKey, Long>()
    private val cellLeases = HashMap<ObservedCellKey, AutoCloseable>()
    private val versions = HashMap<String, Long>()
    // Callbacks also check this before failing an in-progress initial snapshot. A replaced
    // source's late failure must never abort its successor.
    private val epochs = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val sourceGate = Any()
    private var temporal: AutoCloseable? = null
    private var temporalAt: Long? = null
    private var lastEvent: TriggerEvent? = null
    private var ruleKey: Map<String, List<ScriptNode>>? = null
    private var ruleLease: AutoCloseable? = null
    private var platformKey: Any? = null
    private var platformLease: WaitObservationLease? = null
    private var delivery: AutoCloseable? = null
    private fun fail(error: Throwable) {
        failure.compareAndSet(null, error)
        val cause = requireNotNull(failure.get())
        abortInitial.get()?.invoke(cause)
        mailbox.close(cause)
    }
    private fun publish(update: WaitUpdate, source: String = "", epoch: Long = 0) {
        synchronized(sourceGate) {
            if (!live.get() || source.isNotEmpty() && epochs[source] != epoch) {
                update.cellLeases.values.forEach { runCatching { it.close() } }
                return
            }
            update.failure?.let { error ->
                update.cellLeases.values.forEach { runCatching { it.close() } }
                fail(error)
                return
            }
        }
        val message = try { Message(update, source, epoch, clock.deliveryLease()) }
        catch (t: Throwable) { update.cellLeases.values.forEach { runCatching { it.close() } }; fail(t); return }
        if (mailbox.trySend(message).isFailure) {
            message.discard()
            if (!live.get()) return
            val error = CapabilityUnavailable("等待事件积压超过 128 项，已停止以避免漏判")
            fail(error)
        }
    }
    private fun own(resource: AutoCloseable) { resources += resource }
    private fun apply(update: WaitUpdate) {
        val pending = update.cellLeases.toMutableMap()
        var primary: Throwable? = null
        try {
            update.failure?.let { throw it }
            samples.putAll(update.samples)
            update.cells.forEach { (key, cell) ->
                if (update.revision >= (cellVersions[key] ?: -1)) {
                    cells[key] = cell; cellVersions[key] = update.revision
                    cellLeases.remove(key)?.close()
                    pending.remove(key)?.let { cellLeases[key] = it }
                }
            }
            bindings[SAMPLES] = samples.toMap()
            bindings[ObservedCells.KEY] = cells.toMap()
            update.event?.let { lastEvent = it; bindings["waitEvent"] = EventContextBindings.from(it) }
        } catch (t: Throwable) { primary = t; throw t }
        finally {
            var cleanup: Throwable? = null
            pending.values.forEach { resource -> try { resource.close() } catch (t: Throwable) {
                if (cleanup == null) cleanup = t else cleanup!!.addSuppressed(t)
            } }
            cleanup?.let { if (primary != null) primary.addSuppressed(it) else throw it }
        }
    }
    private fun references() = RuntimeInputReferences(host, bindings, owner)
    private fun variableDependencies(nodes: List<ScriptNode>, spec: WaitUntilSpec): Map<Pair<VariableRegistry, VariableRegistry.Space>, Set<String>> {
        val keys = LinkedHashMap<Pair<VariableRegistry, VariableRegistry.Space>, MutableSet<String>>()
        val source = references()
        fun add(kind: InputReferences.Kind, name: String) {
            if (kind == InputReferences.Kind.CONTEXT) return
            // Passed command arguments are immutable for this invocation, not live saved parameters.
            if (kind == InputReferences.Kind.PARAMETER && (bindings["__hukori_arguments"] as? Map<*, *>)?.containsKey(name) == true) return
            VariableValues.name(name)
            val registry = if (kind == InputReferences.Kind.LOCAL) bindings["__hukori_locals"] as? VariableRegistry else host.variables
            registry ?: throw CapabilityUnavailable("变量状态源不可用")
            val space = if (kind == InputReferences.Kind.PARAMETER) registry.space(owner) else registry.global
            keys.getOrPut(registry to space) { linkedSetOf() } += name
        }
        fun scan(value: JsonElement) {
            when (value) {
                is JsonObject -> value.values.forEach(::scan)
                is JsonArray -> value.forEach(::scan)
                is JsonPrimitive -> if (value.isString) InputReferences.observedDependencies(value.content, source).forEach { (kind, name) -> add(kind, name) }
            }
        }
        nodes.forEach { node ->
            if (node.provider in VariableCapabilities.conditions) {
                val name = (node.configuration + node.boundParameters)["name"]?.jsonPrimitive?.content.orEmpty()
                add(when { node.provider.contains(".command.") -> InputReferences.Kind.PARAMETER
                    node.provider.contains(".local.") -> InputReferences.Kind.LOCAL
                    else -> InputReferences.Kind.GLOBAL }, name)
            }
            scan(JsonObject(node.configuration + node.boundParameters))
            // Scripts are opaque, but recognized input tokens still observe their referenced cells.
            scan(JsonPrimitive(node.source))
        }
        (spec.wakeEvents + if (spec.quitEnabled) spec.quitEvents else emptyList()).forEach { scan(Wire.json.encodeToJsonElement(it.spec)) }
        return keys.mapValues { it.value.toSet() }
    }
    private fun ruleSubscriptions(nodes: List<ScriptNode>) {
        val byId = nodes.filter { it.provider == ControlCapabilities.RULE_ENABLED }.groupBy { node ->
            InputReferences.resolve(ControlCapabilities.text(node, "ruleId"), references()).value as? String
                ?: error("自动指令 ID 需要文本")
        }
        if (byId == ruleKey) return
        val epoch = (epochs["rules"] ?: 0) + 1
        synchronized(sourceGate) { epochs["rules"] = epoch }
        var seed: WaitUpdate? = null
        var first = true // subscribe must seed synchronously, serialized with its commits
        val next = if (byId.isEmpty()) null else host.observeRuleStates(byId.keys) { snapshot ->
            val updates = LinkedHashMap<String, ObservedCondition>()
            snapshot.states.forEach { (rule, state) -> byId[rule].orEmpty().forEach { node ->
                updates[node.id] = ObservedCondition { actual, _ -> RuleStateConditions.match(state, ControlCapabilities.text(actual, "state", "ON") == "ON") }
            } }
            val update = WaitUpdate(samples = updates, revision = snapshot.revision, failure = snapshot.failure)
            if (first) { first = false; seed = update } else publish(update, "rules", epoch)
        }
        if (byId.isNotEmpty() && seed == null) { next?.close(); error("自动指令状态源未提供初始快照") }
        val old = ruleLease
        ruleLease = next; ruleKey = byId; versions.remove("rules")
        try { seed?.let { apply(it); versions["rules"] = it.revision } }
        finally { old?.close() }
    }
    private suspend fun platformSubscriptions(nodes: List<ScriptNode>, spec: WaitUntilSpec) {
        val port = host.conditionObservations
        val platform = nodes.filter { port?.supports(it.provider) == true }
        val wake = spec.wakeEvents.filter { it.enabled }
        val quit = if (spec.quitEnabled) spec.quitEvents.filter { it.enabled } else emptyList()
        if (platform.isEmpty() && wake.isEmpty() && quit.isEmpty()) return
        requireNotNull(port) { "当前执行环境没有事件订阅服务" }
        val request = WaitObservationRequest(id, owner, token.executionScope, platform, wake, quit,
            RuntimeInputReferences(host, HashMap(bindings), owner))
        val key = port.dependencyKey(request)
        if (platformLease != null && key == platformKey) return
        val epoch = (epochs["platform"] ?: 0) + 1
        synchronized(sourceGate) { epochs["platform"] = epoch }
        val next = port.subscribe(request) { publish(it, "platform", epoch) }
        try {
            val seed = awaitInitial(next.initial)
            checkActive()
            require(platform.all { it.id in seed.samples }) { "条件状态源没有提供完整初始快照" }
            val old = platformLease
            platformLease = next; platformKey = key
            try { apply(seed) } finally { old?.close() }
        } catch (t: Throwable) {
            if (platformLease !== next) try { next.close() } catch (cleanup: Throwable) { t.addSuppressed(cleanup) }
            throw t
        }
    }
    private fun scheduleTime(nodes: List<ScriptNode>) {
        // A late alarm is a wake-up, not a historical snapshot of every other condition.
        // Never combine an old wall time with a later variable/device state.
        val now = clock.now()
        val source = references()
        val times = nodes.filter { it.provider in StateConditions.temporal }.map { node ->
            val spec = SystemControls.resolve(node, source).content as StateConditions.TimeSpec
            samples[node.id] = ObservedCondition { actual, input ->
                (SystemControls.resolve(actual, input).content as StateConditions.TimeSpec).matches(now)
            }
            WaitTimeBoundaries.next(spec, now)
        }
        bindings[SAMPLES] = samples.toMap()
        val boundary = times.filterNotNull().minOrNull()
        val next = boundary?.let { clock.elapsedMillis() + Duration.between(now, it).toMillis().coerceAtLeast(0) + 1 }
        if (next != temporalAt) {
            temporal?.close(); temporal = null; temporalAt = next
            if (next != null) temporal = clock.at(next) { publish(WaitUpdate()) }
        }
    }
    private fun checkActive() { failure.get()?.let { throw it }; token.check(); host.checkScope(token.executionScope) }
    suspend fun await(spec: WaitUntilSpec, evaluate: suspend (FlowCondition) -> Boolean): Map<String, Any?> {
        val started = clock.elapsedMillis()
        val duration = ControlCapabilities.timeout(InputReferences.render(InputReferences.resolve(spec.timeoutMs, references()).value))
        val deadline = if (duration == 0L) Long.MAX_VALUE else started + duration
        val target = ControlCapabilities.conditionNodes(spec.condition)
        require(target.isNotEmpty()) { "需要至少一个启用的等待条件" }
        val nodes = (target + if (spec.quitEnabled) ControlCapabilities.conditionNodes(spec.quitCondition) else emptyList()).distinctBy { it.id }
        fun automatic(node: ScriptNode) = node.provider in VariableCapabilities.conditions || node.provider == ControlCapabilities.RULE_ENABLED ||
            node.provider in StateConditions.temporal || host.conditionObservations?.supports(node.provider) == true
        require(target.all(::automatic) || spec.wakeEvents.any { it.enabled }) { "脚本或不可观察的条件需要配置补充事件，等待不会轮询" }
        var primary: Throwable? = null
        try {
            if (deadline != Long.MAX_VALUE) own(clock.at(deadline) {
                if (live.get()) { fail(DeadlineExceeded()); timeout() }
            })
            own(token.onCancellation { fail(CancellationException("执行已取消")) })
            variableDependencies(nodes, spec).forEach { (targetSpace, names) ->
                val (registry, space) = targetSpace
                var seed: WaitUpdate? = null
                var first = true
                own(registry.observeCells(space, names) { values, revision, error ->
                    val mapped = values.mapKeys { ObservedCellKey(registry, space.owner, it.key) }
                    val retained = LinkedHashMap<ObservedCellKey, AutoCloseable>()
                    val update = try {
                        mapped.forEach { (key, cell) -> retained[key] = registry.retainObservedCell(cell) }
                        WaitUpdate(cells = mapped, revision = revision, failure = error, cellLeases = retained)
                    } catch (t: Throwable) { retained.values.forEach { it.close() }; WaitUpdate(failure = t) }
                    if (first) { first = false; seed = update } else publish(update)
                })
                apply(requireNotNull(seed) { "变量状态源未提供初始快照" })
            }
            if (nodes.any { it.provider in StateConditions.temporal }) own(clock.changes { publish(WaitUpdate()) })
            ruleSubscriptions(nodes)
            platformSubscriptions(nodes, spec)
            var event: WaitUpdate? = null
            while (true) {
                checkActive()
                if (clock.elapsedMillis() >= deadline) { timeout(); throw DeadlineExceeded() }
                ruleSubscriptions(nodes)
                platformSubscriptions(nodes, spec)
                scheduleTime(nodes)
                if (event?.quit == true && (!ControlCapabilities.active(spec.quitCondition) || evaluate(spec.quitCondition)))
                    throw CancellationException("退出事件及条件已满足，提前结束本次执行")
                if (evaluate(spec.condition)) {
                    checkActive()
                    if (clock.elapsedMillis() >= deadline) { timeout(); throw DeadlineExceeded() }
                    return mapOf("reason" to "MATCHED", "elapsedMs" to (clock.elapsedMillis() - started), "event" to lastEvent?.let(EventContextBindings::from))
                }
                delivery?.close(); delivery = null
                idle()
                var message: Message
                while (true) {
                    message = mailbox.receive()
                    try { checkActive() } catch (t: Throwable) { message.discard(); throw t }
                    if (message.source.isNotEmpty() && message.epoch != epochs[message.source] ||
                        message.source == "rules" && message.update.revision <= (versions["rules"] ?: -1)) message.discard()
                    else break
                }
                delivery = message.wake
                event = message.update
                if (message.source == "rules") versions["rules"] = message.update.revision
                apply(message.update)
            }
        } catch (t: Throwable) { primary = t; throw t }
        finally {
            live.set(false); abortInitial.set(null); mailbox.cancel()
            val failures = ArrayList<Throwable>()
            (listOfNotNull(delivery, temporal, platformLease, ruleLease) + resources.asReversed() + cellLeases.values).forEach {
                try { it.close() } catch (t: Throwable) { failures += t }
            }
            temporal = null; platformLease = null; ruleLease = null
            resources.clear(); samples.clear(); cells.clear(); cellLeases.clear(); cellVersions.clear(); versions.clear(); epochs.clear(); ruleKey = null; platformKey = null
            bindings.remove(SAMPLES); bindings.remove(ObservedCells.KEY); bindings.remove("waitEvent")
            if (primary != null) failures.forEach(primary::addSuppressed)
            else if (failures.isNotEmpty()) throw failures.first().also { first -> failures.drop(1).forEach(first::addSuppressed) }
        }
    }
    private suspend fun awaitInitial(future: CompletableFuture<WaitUpdate>): WaitUpdate = suspendCancellableCoroutine { continuation ->
        // A broken source or a full mailbox can happen before registration finishes. Wake this
        // suspension directly; waiting for that same source's future would otherwise deadlock.
        val pending = AtomicReference(continuation)
        val abortSlot = abortInitial // future callbacks must not retain the whole waiting frame
        val abort: (Throwable) -> Unit = { error -> pending.getAndSet(null)?.resumeWithException(error) }
        abortSlot.set(abort)
        continuation.invokeOnCancellation { pending.set(null); abortSlot.compareAndSet(abort, null) }
        future.whenComplete { value, error ->
            val target = pending.getAndSet(null)
            abortSlot.compareAndSet(abort, null)
            if (error == null) {
                if (target == null) value.cellLeases.values.forEach { runCatching { it.close() } }
                else target.resume(value, onCancellation = { _, abandoned, _ -> abandoned.cellLeases.values.forEach { runCatching { it.close() } } })
            } else target?.resumeWithException(error)
        }
        failure.get()?.let(abort)
    }
}
