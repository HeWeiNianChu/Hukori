package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.time.ZonedDateTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** Samples are immutable source facts. Matching runs on the engine, never on a source callback. */
fun interface ObservedCondition { fun matches(node: ScriptNode, source: InputReferences.Source): Boolean }
data class ObservedCellKey(val registry: VariableRegistry, val owner: String, val name: String)
data class WaitUpdate(
    val samples: Map<String, ObservedCondition> = emptyMap(),
    val cells: Map<ObservedCellKey, VariableRegistry.Cell?> = emptyMap(),
    val revision: Long = 0,
    val event: TriggerEvent? = null,
    val quit: Boolean = false,
    val failure: Throwable? = null,
    val wallTime: ZonedDateTime? = null,
    val cellLeases: Map<ObservedCellKey, AutoCloseable> = emptyMap(),
)
data class WaitObservationRequest(val id: String, val owner: String, val user: Long,
    val conditions: List<ScriptNode>, val wakeEvents: List<TriggerInstance>, val quitEvents: List<TriggerInstance>,
    val references: InputReferences.Source)
interface WaitObservationLease : AutoCloseable {
    /** Seeds are separate from subsequent transitions: initialization never drains/conflates them. */
    val initial: CompletableFuture<WaitUpdate>
}
interface ConditionObservationPort {
    fun supports(provider: String): Boolean
    /** Only identities requiring a new subscription, not predicates rematched against a sample. */
    fun dependencyKey(request: WaitObservationRequest): Any = Unit
    fun subscribe(request: WaitObservationRequest, publish: (WaitUpdate) -> Unit): WaitObservationLease
}
interface WaitClock {
    fun elapsedMillis(): Long
    fun now(): ZonedDateTime = ZonedDateTime.now()
    /** One business deadline. Implementations must not reschedule in order to query state. */
    fun at(elapsedMillis: Long, callback: () -> Unit): AutoCloseable
    fun changes(callback: () -> Unit): AutoCloseable = AutoCloseable { }
    /** Bounded callback-to-consumer handoff only; never held by an idle wait. */
    fun deliveryLease(): AutoCloseable = AutoCloseable { }
}

/** Evaluation snapshots are private to a waiting frame, not mutable global thread state. */
object ObservedCells {
    const val KEY = "__hukori_observed_cells"
    @Suppress("UNCHECKED_CAST") private fun values(bindings: Map<String, Any?>) = bindings[KEY] as? Map<ObservedCellKey, VariableRegistry.Cell?>
    /** A branch starts from the same committed local values as its waiting parent.
     * Null entries mean observed deletion, even if the live cell has already returned. */
    fun localDefinitions(registry: VariableRegistry, bindings: Map<String, Any?>): Map<String, VariableValue?> =
        values(bindings).orEmpty().filterKeys { it.registry === registry && it.owner == registry.global.owner }
            .mapKeys { it.key.name }.mapValues { it.value?.definition }
    /** The waiter owns the retained samples. Children borrow them only during evaluation. */
    fun rebindLocals(parent: VariableRegistry, child: VariableRegistry, bindings: Map<String, Any?>): Map<ObservedCellKey, VariableRegistry.Cell?>? =
        values(bindings)?.mapKeys { (key, _) ->
            if (key.registry === parent && key.owner == parent.global.owner) key.copy(registry=child, owner=child.global.owner) else key
        }
    fun cell(registry: VariableRegistry, space: VariableRegistry.Space, name: String, bindings: Map<String, Any?>): VariableRegistry.Cell? {
        val key = ObservedCellKey(registry, space.owner, name)
        val values = values(bindings)
        return if (values?.containsKey(key) == true) values[key] else registry.cell(space, name)
    }
    fun names(registry: VariableRegistry, space: VariableRegistry.Space, bindings: Map<String, Any?>): Collection<String> {
        val observed = values(bindings).orEmpty().filterKeys { it.registry === registry && it.owner == space.owner }
        return (registry.names(space).toSet() - observed.keys.map { it.name }.toSet()) + observed.filterValues { it != null }.keys.map { it.name }
    }
}

/** Exact truth boundaries; no minute ticks. Clock/timezone notifications rebuild this deadline. */
object WaitTimeBoundaries {
    fun next(spec: StateConditions.TimeSpec, now: ZonedDateTime): ZonedDateTime? = when (spec) {
        is StateConditions.MinuteRange -> {
            if (spec.start == spec.end) null else {
                val rules = now.zone.rules
                val candidates = (0..2).flatMap { day -> listOf(spec.start, spec.end).flatMap { minute ->
                    val local = now.toLocalDate().plusDays(day.toLong()).atTime(minute / 60, minute % 60)
                    // Both occurrences in an overlap can change truth; a gap changes at its transition.
                    rules.getValidOffsets(local).map { ZonedDateTime.ofLocal(local, now.zone, it) }
                        .ifEmpty { listOf(local.atZone(now.zone)) }
                } }.toMutableList()
                rules.nextTransition(now.toInstant())?.let { candidates += it.instant.atZone(now.zone) }
                candidates.filter { it.isAfter(now) && spec.matches(it.minusNanos(1)) != spec.matches(it) }.minOrNull()
            }
        }
        is StateConditions.Weekdays -> (1..7).map { now.toLocalDate().plusDays(it.toLong()).atStartOfDay(now.zone) }
            .firstOrNull { spec.matches(it) != spec.matches(now) }
        is StateConditions.Dates -> listOf(spec.start.atStartOfDay(now.zone), spec.end.plusDays(1).atStartOfDay(now.zone)).filter { it.isAfter(now) }.minOrNull()
    }
}

/** Commit snapshots used by both the condition and waits. Missing is distinct from disabled. */
data class RuleSwitchState(val automatic: Boolean, val enabled: Boolean)
data class RuleSwitchSnapshot(val states: Map<String, RuleSwitchState?>, val revision: Long, val failure: Throwable? = null)
class RuleSwitchEvents : AutoCloseable {
    private val gate = Any()
    private var revision = 0L
    private var closed = false
    private class Listener(val ids: Set<String>, val callback: (RuleSwitchSnapshot) -> Unit)
    private val listeners = LinkedHashSet<Listener>()
    fun subscribe(ids: Set<String>, read: () -> Map<String, RuleSwitchState?>, callback: (RuleSwitchSnapshot) -> Unit): AutoCloseable = synchronized(gate) {
        check(!closed) { "自动指令状态源已关闭" }
        require(ids.isNotEmpty() && ids.size <= 512 && listeners.size < 2048)
        val listener = Listener(ids.toSet(), callback); listeners += listener
        try { callback(RuleSwitchSnapshot(read(), revision)) } catch (t: Throwable) { listeners -= listener; throw t }
        val closed = AtomicBoolean()
        AutoCloseable { if (closed.compareAndSet(false, true)) synchronized(gate) { listeners -= listener } }
    }
    /** Call with the committed values, not a later store read. Callbacks only enqueue bounded data. */
    fun committed(states: Map<String, RuleSwitchState?>) = synchronized(gate) {
        check(!closed) { "自动指令状态源已关闭" }
        val version = ++revision
        listeners.toList().forEach { listener ->
            val changed = states.filterKeys { it in listener.ids }
            if (changed.isNotEmpty()) runCatching { listener.callback(RuleSwitchSnapshot(changed, version)) }
        }
    }
    val listenerCount get() = synchronized(gate) { listeners.size }
    override fun close(): Unit = synchronized(gate) {
        if (closed) return
        closed = true
        val final = RuleSwitchSnapshot(emptyMap(), ++revision, java.util.concurrent.CancellationException("自动指令状态源已关闭"))
        val remaining = listeners.toList(); listeners.clear()
        remaining.forEach { runCatching { it.callback(final) } }
    }
}

object RuleStateConditions {
    fun match(state: RuleSwitchState?, enabled: Boolean): Boolean {
        val actual = state ?: throw CapabilityUnavailable("自动指令不存在或已删除")
        if (!actual.automatic) throw CapabilityUnavailable("目标不是自动指令")
        return actual.enabled == enabled
    }
    fun register(handlers: CapabilityHandlers, host: RuntimeHost) {
        handlers.register(ControlCapabilities.RULE_ENABLED, ActionHandler { node, bindings, token ->
            token.check(); host.checkScope(token.executionScope)
            val id = InputReferences.resolve(ControlCapabilities.text(node, "ruleId"), RuntimeInputReferences(host, bindings)).value as? String
                ?: error("自动指令 ID 需要文本")
            val rule = host.data?.rule(id) ?: if (host.data == null) host.snapshot().rules.find { it.id == id } else null
            match(rule?.let { RuleSwitchState(!it.isCommand, it.enabled) }, ControlCapabilities.text(node, "state", "ON") == "ON")
        }, ConditionHandler { it as? Boolean ?: error("开关条件必须返回 Boolean") })
    }
}
