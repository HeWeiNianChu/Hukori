package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/** Handlers are registered once; catalog size never participates in execution dispatch. */
fun interface ActionHandler { fun execute(node: ScriptNode, bindings: Map<String, Any?>, token: RunToken): Any? }
fun interface ConditionHandler { fun matches(value: Any?): Boolean }
interface TriggerProvider { val id: String; fun matches(spec: TriggerSpec, event: TriggerEvent): Boolean }
class CapabilityHandlers {
    private val actions = HashMap<String, ActionHandler>()
    private val conditions = HashMap<String, ConditionHandler>()
    private val preparers = HashMap<String, (ScriptNode) -> PreparedScript>()
    fun registerPrepared(id: String, prepare: (ScriptNode) -> PreparedScript, condition: ConditionHandler) {
        register(id, ActionHandler { n,b,t -> prepare(n).use { it.execute(b,t) } }, condition)
        preparers[id] = prepare
    }
    fun prepare(node: ScriptNode): PreparedScript? = preparers[node.handlerId]?.invoke(node)
    fun register(id: String, action: ActionHandler, condition: ConditionHandler) { check(actions.putIfAbsent(id, action) == null); conditions[id] = condition }
    fun contains(id: String) = id in actions && id in conditions
    fun execute(id: String, node: ScriptNode, bindings: Map<String, Any?>, token: RunToken) = (actions[id] ?: error("未知动作处理器：$id")).execute(node, bindings, token)
    fun matches(id: String, result: Any?) = (conditions[id] ?: error("未知条件处理器：$id")).matches(result)
}

class TriggerRouter(private val extensions: Map<String,TriggerProvider> = emptyMap(), private val inputSource: ((RuleDefinition, TriggerEvent) -> InputReferences.Source)? = null) {
    init { require(extensions.all{it.key==it.value.id && it.key !in Providers.triggers}) }
    data class Subscription(val rule: RuleDefinition, val trigger: TriggerInstance, val references: ((TriggerEvent) -> InputReferences.Source)? = null,
        val telephonyKey: String = java.util.UUID.randomUUID().toString(), val touchIdleKey: String = "",
        val authenticationKey: String = "") {
        val subscriptionKey = JsonPrimitive("${rule.id}:${trigger.id}")
        val applicationTargets = ApplicationTargetSelection.from(trigger.spec)
        val broadcastAction = if (trigger.spec.provider == Providers.BROADCAST) runCatching {
            val spec = trigger.spec
            val fixedParameters = if (spec.broadcast.mode == BroadcastMode.RECEIVER &&
                spec.broadcast.receiverActions.any(InputReferences::mayDeferValidation))
                references?.invoke(TriggerEvent(provider = Providers.BROADCAST, userId = 0)) else null
            BroadcastTriggers.preparedAction(spec, rule, fixedParameters)
        }.getOrElse { TriggerTextMatching.effective(trigger.spec, "action") } else null
        val contentMatches = TriggerTextMatching.prepare(if (trigger.spec.provider == Providers.BROADCAST &&
            trigger.spec.broadcast.mode == BroadcastMode.RECEIVER) trigger.spec.copy(broadcast = trigger.spec.broadcast.copy(
                receiverActions = requireNotNull(broadcastAction).patterns)) else trigger.spec, references)
        val keyFingerprint = if(trigger.spec.provider in KeyTriggers.ids) KeyTriggers.fingerprint(KeyTriggers.parse(trigger.spec)) else ""
        val fileWatchKey = if(trigger.spec.provider in FileMediaTriggers.files) FileMediaTriggers.watch(trigger.spec).key else null
        val timeKey = if(trigger.spec.provider in TimeTriggers.ids) TimeTriggers.parse(trigger.spec).fingerprint else ""
    }
    data class Plan(val revision: Long, val byKey: Map<String, List<Subscription>>, val providers: Set<String>,
        val broadcastExtras: Map<String, Set<String>>, val settingKeys: Set<String>, val wildcardBroadcastExtras: Set<String>? = null,
        val broadcasts: BroadcastRoutingPlan = BroadcastRoutingPlan()) {
        // Derive from this view so copy(byKey = filteredRows) keeps wait ownership intact.
        // Action strings are prepared once, avoiding a joined source/action key per event.
        val broadcastByAction: Map<BroadcastMode, Map<String, List<Subscription>>> =
            BroadcastMode.entries.associateWith { mode ->
                val prefix = "${BroadcastTriggers.sourceKey(mode)}:"
                buildMap {
                    for ((key, rows) in byKey) {
                        if (key.startsWith(prefix)) put(key.substring(prefix.length), rows)
                    }
                }
            }
    }
    @Volatile var plan = Plan(0, emptyMap(), emptySet(), emptyMap(), emptySet()); private set
    @Volatile private var applicationSets = ApplicationSetTargetIndex.EMPTY
    private val applicationSetLock = Any()
    @Volatile private var applicationSetEpoch = 0L
    fun acceptsApplicationUser(owner: Int, target: Int) = applicationSets.acceptsUser(owner, target)
    fun acceptsApplicationEvent(owner: Int, target: Int, provider: String) = applicationSets.acceptsEvent(owner, target, provider)
    fun applicationSetPreparationEpoch(): Long = applicationSetEpoch
    fun updateApplicationSets(index: ApplicationSetTargetIndex, expectedEpoch: Long? = null) = synchronized(applicationSetLock) {
        if (expectedEpoch == null || expectedEpoch == applicationSetEpoch) {
            if (index === ApplicationSetTargetIndex.EMPTY) applicationSetEpoch++
            applicationSets = index.preservingNewerSettings(applicationSets)
        }
    }
    fun updateApplicationSetSettings(user: Int, settings: ApplicationSetsSettings, revision: Long) = synchronized(applicationSetLock) {
        applicationSets = applicationSets.withSettings(user, settings, revision)
    }
    fun invalidateApplicationSetDirectory(user: Int) = synchronized(applicationSetLock) {
        if (applicationSets.userId == user) applicationSets = applicationSets.withoutPresets()
    }
    private val authenticationLock = Any()
    private val authenticationProgress = HashMap<String, AuthenticationProgress>()
    private class AuthenticationProgress(var sinceNanos: Long) {
        val failures = HashMap<Pair<Int, String>, FailureStreak>()
        val resets = HashMap<Int, Long>()
        val deliveries = object : LinkedHashMap<Pair<Int, String>, Boolean>(64, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Int, String>, Boolean>?) = size > 512
        }
        fun reset(user: Int, capturedNanos: Long) {
            failures.entries.removeAll { (key, streak) ->
                if (key.first != user) false else {
                    streak.captures.removeAll { it <= capturedNanos }
                    if (streak.firedAt?.let { it <= capturedNanos } == true) streak.firedAt = null
                    streak.captures.isEmpty() && streak.firedAt == null
                }
            }
        }
    }
    private class FailureStreak {
        // Bounded by the validated threshold; timestamps preserve failures captured after
        // a delayed success/USER_PRESENT reset. A latch belongs to the triggering capture.
        val captures = ArrayList<Long>()
        var firedAt: Long? = null
    }
    private var authenticationObservationReady = true
    fun authenticationObservation(available: Boolean) = synchronized(authenticationLock) {
        if (authenticationObservationReady != available) {
            authenticationObservationReady = available
            authenticationObservationGap()
        }
    }
    /** A lost source invalidates continuity; queued captures from before the gap stay retired. */
    fun authenticationObservationGap() = synchronized(authenticationLock) {
        val now = System.nanoTime()
        plan.byKey[Providers.AUTHENTICATION].orEmpty().filter { it.trigger.spec.authentication.failureThreshold != null }.forEach { row ->
            authenticationProgress[row.authenticationKey]?.let { state ->
                state.failures.clear(); state.resets.clear(); state.sinceNanos = now
            }
        }
    }
    fun replace(rules: Collection<RuleDefinition>, revision: Long) {
        val previousAuthentication = plan.byKey[Providers.AUTHENTICATION].orEmpty().associateBy { it.rule.id to it.trigger.id }
        val previousTelephony = plan.byKey.values.flatten().filter { it.trigger.spec.provider in TelephonyTriggers.ids }
            .associateBy { it.rule.id to it.trigger.id }
        val previousIdle = plan.byKey[TouchIdleTriggers.ID].orEmpty().associateBy { it.rule.id to it.trigger.id }
        val rows = rules.filter { it.enabled }.map(InputReferences::normalize).flatMap { r -> r.triggerInstances().filter { it.enabled && it.spec.provider != Providers.HOOK }.map { trigger ->
            val previous = previousTelephony[r.id to trigger.id]?.takeIf { old -> old.trigger.spec == trigger.spec &&
                old.trigger.contextKeyOverrides == trigger.contextKeyOverrides && old.rule.parameters == r.parameters && old.rule.commandParameters == r.commandParameters }
            Subscription(r, trigger, inputSource?.let { source -> { event -> source(r,event) } } ?: { event -> object: InputReferences.Source {
            private val bindings=EventContextBindings.from(event)
            override fun names(kind: InputReferences.Kind)=if(kind==InputReferences.Kind.PARAMETER)(r.parameters.keys+r.commandParameters.keys)else emptySet<String>()
            override fun get(kind: InputReferences.Kind,name:String):InputReferences.Value?=when(kind){
                InputReferences.Kind.CONTEXT -> if(bindings.containsKey(name))InputReferences.Value(bindings[name])else null
                InputReferences.Kind.PARAMETER -> (r.commandParameters[name]?.let{InputReferences.Value(it.value())} ?: r.parameters[name]?.let{InputReferences.Value(it)})
                else -> null
            }
        } }, previous?.telephonyKey ?: java.util.UUID.randomUUID().toString(),
            if(trigger.spec.provider == TouchIdleTriggers.ID) previousIdle[r.id to trigger.id]?.takeIf {
                TouchIdleTriggers.parse(it.trigger.spec) == TouchIdleTriggers.parse(trigger.spec)
            }?.touchIdleKey ?: java.util.UUID.randomUUID().toString() else "",
            previousAuthentication[r.id to trigger.id]?.takeIf {
                trigger.spec.provider == Providers.AUTHENTICATION && it.trigger.spec.authentication == trigger.spec.authentication
            }?.authenticationKey ?: if (trigger.spec.provider == Providers.AUTHENTICATION) java.util.UUID.randomUUID().toString() else "") } }
        val index = HashMap<String, MutableList<Subscription>>()
        val broadcasts = BroadcastRoutingPlan.prepare(rows)
        val settings = HashSet<String>()
        rows.forEach { row -> val s = row.trigger.spec
            when(s.provider) {
                in KeyTriggers.ids -> index.getOrPut("${s.provider}:${row.rule.id}"){ArrayList()}.add(row)
                in TimeTriggers.ids -> index.getOrPut("${s.provider}:${row.rule.id}:${row.trigger.id}"){ArrayList()}.add(row)
                Providers.BROADCAST -> {
                    if ("${row.rule.id}:${row.trigger.id}" !in broadcasts.problems) {
                        val key = BroadcastTriggers.sourceKey(s.broadcast.mode)
                        val actions = BroadcastTriggers.exactActions(requireNotNull(row.broadcastAction))
                        if (actions == null) index.getOrPut(key) { ArrayList() }.add(row)
                        else actions.forEach { action -> index.getOrPut("$key:$action") { ArrayList() }.add(row) }
                    }
                }
                Providers.SETTING -> { val key = "${s.setting.namespace}:${s.setting.key}"; settings.add(key);index.getOrPut("${s.provider}:$key"){ArrayList()}.add(row) }
                else -> { require(s.provider in Providers.triggers || s.provider in extensions){"触发来源不可用：${s.provider}"}; index.getOrPut(s.provider){ArrayList()}.add(row) }
            }
        }
        val authenticationKeys = rows.filter { it.trigger.spec.provider == Providers.AUTHENTICATION }.map { it.authenticationKey }.toSet()
        val prepared = Plan(revision, index.mapValues { it.value.toList() }, rows.map { it.trigger.spec.provider }.toSet(), broadcasts.highExtras, settings, broadcasts.wildcardExtras, broadcasts)
        synchronized(authenticationLock) {
            authenticationProgress.keys.retainAll(authenticationKeys)
            val now = System.nanoTime()
            authenticationKeys.forEach { authenticationProgress.getOrPut(it) { AuthenticationProgress(now) } }
            plan = prepared
        }
    }
    fun candidates(event: TriggerEvent, view: Plan = plan): List<Subscription> {
        // Retired/wait snapshots can be empty; avoid even parsing a broadcast without candidates.
        if (event.provider == Providers.BROADCAST && view.byKey.isEmpty()) return emptyList()
        fun value(key: String) = (event.values[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val broadcastMode = if (event.provider == Providers.BROADCAST) BroadcastTriggers.eventMode(event) else null
        val broadcastSource = broadcastMode?.let(BroadcastTriggers::sourceKey)
        val exact = if (broadcastMode != null) {
            view.broadcastByAction.getValue(broadcastMode)[value("action")].orEmpty()
        } else {
            val key = when (event.provider) {
                in KeyTriggers.ids -> "${event.provider}:${value("ruleId")}"
                in TimeTriggers.ids -> "${event.provider}:${value("ruleId")}:${value("triggerId")}"
                Providers.SETTING -> "${event.provider}:${value("namespace")}:${value("key")}"
                else -> event.provider
            }
            view.byKey[key].orEmpty()
        }
        val wildcard = broadcastSource?.let { view.byKey[it] }.orEmpty()
        // Broadcast exact and wildcard buckets are disjoint; keep byKey authoritative for wait snapshots.
        val candidates = when {
            broadcastMode == null -> exact.distinct()
            exact.isEmpty() -> wildcard
            wildcard.isEmpty() -> exact
            else -> exact + wildcard
        }
        if (candidates.isEmpty()) return emptyList()
        val applicationIndex = applicationSets
        val applicationOwners = if (event.provider in ApplicationTriggers.ids || event.provider == ScreenshotTriggers.ID)
            ((event.values["packages"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty() +
                listOfNotNull((event.values["packageName"] as? JsonPrimitive)?.contentOrNull)).filter(String::isNotBlank) else emptyList()
        val eligibleKeys = event.values["eligibleSubscriptions"] as? JsonArray
        // Avoid quadratic membership checks when one ordinary action serves many subscriptions.
        // Small groups keep their prepared list and need no additional allocation.
        val eligible: Collection<JsonElement>? = if (eligibleKeys != null &&
            broadcastMode == BroadcastMode.RECEIVER && candidates.size > 8 && eligibleKeys.size > 8)
            eligibleKeys.toHashSet() else eligibleKeys
        return candidates.filter { row -> val spec = row.trigger.spec
            row.contentMatches(event) && when(spec.provider) {
                Providers.AUTHENTICATION -> value("method") in spec.authentication.methods && value("result") in spec.authentication.results
                Providers.CREDENTIAL -> value("change") in spec.credential.changes
                Providers.BROADCAST -> spec.broadcast.mode == broadcastMode &&
                    (spec.broadcast.mode != BroadcastMode.RECEIVER || eligible?.contains(row.subscriptionKey) == true) &&
                    (spec.broadcast.senderPackage.isBlank() || value("senderPackage") == spec.broadcast.senderPackage) &&
                    (spec.broadcast.targetPackage.isBlank() || value("targetPackage") == spec.broadcast.targetPackage) &&
                    (!event.truncated || spec.broadcast.extras.isEmpty()) && spec.broadcast.extras.all { (key, expected) -> (event.values["extras"] as? JsonObject)?.get(key)?.let { (it as? JsonPrimitive)?.content } == expected }
                Providers.SETTING -> (!event.truncated || !spec.setting.matchOld && !spec.setting.matchNew) && (!spec.setting.matchOld || valueOrNull(event.values["oldValue"]) == spec.setting.oldValue) &&
                    (!spec.setting.matchNew || valueOrNull(event.values["newValue"]) == spec.setting.newValue)
                in KeyTriggers.ids -> value("ruleId") == row.rule.id &&
                    (if(event.triggerIds.isEmpty())value("triggerId")==row.trigger.id else row.trigger.id in event.triggerIds) && value("configurationKey") == row.keyFingerprint
                in TimeTriggers.ids -> value("ruleId") == row.rule.id && value("triggerId") == row.trigger.id &&
                    value("scheduleKey") == row.timeKey
                ScreenContent.WATCH -> value("ruleId") == row.rule.id && value("triggerId") == row.trigger.id && value("configurationKey") == ScreenContent.configurationKey(row.trigger.spec.configuration)
                TouchIdleTriggers.ID -> value("ruleId") == row.rule.id && value("triggerId") == row.trigger.id &&
                    value("subscriptionKey") == row.touchIdleKey && TouchIdleTriggers.matches(spec,event)
                ScreenshotTriggers.ID -> ScreenshotTriggers.matches(spec,event,applicationIndex.matches(row.applicationTargets,event.userId,applicationOwners))
                in ApplicationTriggers.ids -> ApplicationTriggers.matches(spec,event,applicationIndex.matches(row.applicationTargets,event.userId,applicationOwners))
                VariableTriggers.ID -> VariableTriggers.matches(spec,event)
                NfcTriggers.ID -> NfcTriggers.matches(spec,event)
                in FileMediaTriggers.ids -> FileMediaTriggers.matches(spec,event,row.fileWatchKey)
                in ExternalTriggers.ids -> ExternalTriggers.matches(spec,event)
                in StateTriggers.ids -> StateTriggers.matches(spec,event)
                in DeviceTriggers.ids -> DeviceTriggers.matches(spec,event)
                in TelephonyTriggers.ids -> (spec.provider == TelephonyTriggers.SMS ||
                    (event.values["eligibleSubscriptions"] as? JsonArray)?.contains(JsonPrimitive(row.telephonyKey)) == true) && TelephonyTriggers.matches(spec,event)
                in ScreenTriggers.ids -> (event.provider != ScreenTriggers.UNLOCK || event.values["eligibleSubscriptions"] == null ||
                    eligible?.contains(row.subscriptionKey) == true) &&
                    (event.provider != ScreenTriggers.DURATION ||
                    event.values["ruleId"] == JsonPrimitive(row.rule.id) && (event.values["eligibleTriggerIds"] as? JsonArray)?.contains(JsonPrimitive(row.trigger.id)) == true) && ScreenTriggers.matches(spec,event)
                else -> extensions[spec.provider]?.matches(spec,event) ?: false
            }
        }
    }
    private val smsDeliveries = object : LinkedHashMap<String, Boolean>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 4096
    }
    fun dispatch(event: TriggerEvent, view: Plan = plan, run: (RuleDefinition, TriggerEvent) -> Unit) {
        val matching = candidates(event, view)
        val selected = if (event.provider == Providers.AUTHENTICATION || event.provider == ScreenTriggers.UNLOCK)
            authenticationMatches(event, view, matching) else matching
        selected.groupBy { it.rule.id }.values.forEach { matches ->
            // NORMAL and INCLUDE_BLOCKED are two phases of one reception, not two rule runs.
            if (event.provider == TelephonyTriggers.SMS) {
                val smsId = (event.values["smsId"] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                val keys = view.byKey[TelephonyTriggers.SMS].orEmpty().filter { it.rule.id == matches.first().rule.id }.map { it.telephonyKey }.sorted()
                val key = "${event.userId}:$smsId:${matches.first().rule.id}:${keys.joinToString(",")}"
                if (synchronized(smsDeliveries) { smsDeliveries.put(key, true) != null }) return@forEach
            }
            run(matches.first().rule, TriggerTags.matched(matches.first().rule, event.copy(triggerIds = matches.map { it.trigger.id })))
        }
    }
    fun resetAuthentication(event: TriggerEvent) {
        require(event.provider == ScreenTriggers.UNLOCK)
        authenticationMatches(event, plan, emptyList())
    }
    /** Mutate counters only at occurrence dispatch, never in the repeatable candidates predicate. */
    private fun authenticationMatches(event: TriggerEvent, view: Plan, matching: List<Subscription>): List<Subscription> = synchronized(authenticationLock) {
        val method = (event.values["method"] as? JsonPrimitive)?.contentOrNull
        val result = (event.values["result"] as? JsonPrimitive)?.contentOrNull
        val unlock = event.provider == ScreenTriggers.UNLOCK
        if (!unlock && (event.truncated || method !in AuthenticationSpec().methods || result !in AuthenticationSpec().results))
            return@synchronized emptyList()
        val resets = event.values["authenticationSubscriptions"] as? JsonArray
        val eligible = HashSet<String>()
        for (row in view.byKey[Providers.AUTHENTICATION].orEmpty()) {
            val state = authenticationProgress[row.authenticationKey] ?: continue
            if (event.capturedNanos < state.sinceNanos || event.capturedNanos < (state.resets[event.userId] ?: Long.MIN_VALUE)) continue
            if (unlock && resets != null && JsonPrimitive(row.authenticationKey) !in resets) continue
            if (state.deliveries.put(event.userId to "${event.provider}:${event.id}", true) != null) continue
            if (unlock || result == "SUCCESS") {
                // Reset even if SUCCESS or this method is not selected for triggering.
                state.reset(event.userId, event.capturedNanos)
                state.resets[event.userId] = event.capturedNanos
                eligible += row.authenticationKey
                continue
            }
            val spec = row.trigger.spec.authentication
            if (method !in spec.methods || "FAILURE" !in spec.results) continue
            val threshold = spec.failureThreshold
            if (threshold == null) { eligible += row.authenticationKey; continue }
            if (!authenticationObservationReady || threshold !in 1..AuthenticationSpec.MAX_FAILURE_THRESHOLD) continue
            val key = event.userId to requireNotNull(method)
            val streak = state.failures.getOrPut(key) { FailureStreak() }
            val insertion = streak.captures.binarySearch(event.capturedNanos).let { if (it < 0) -it - 1 else it }
            streak.captures.add(insertion, event.capturedNanos)
            if (streak.captures.size > threshold) streak.captures.removeAt(0)
            if (streak.firedAt == null && streak.captures.size == threshold) {
                streak.firedAt = streak.captures.last()
                eligible += row.authenticationKey
            }
        }
        if (unlock) matching else matching.filter { it.authenticationKey in eligible }
    }

    private fun valueOrNull(v: JsonElement?) = (v as? JsonPrimitive)?.contentOrNull
}

/** Occurrence events never coalesce by method/key. Overflow is counted, never hidden. */
class OccurrenceQueue<T>(capacity: Int = 256, private val consume: (T) -> Unit): AutoCloseable {
    private val queue = ArrayBlockingQueue<T>(capacity)
    val overflow = AtomicLong(); val failed = AtomicLong(); val accepted = AtomicLong(); val processed = AtomicLong()
    @Volatile private var closed = false
    @Volatile private var processing = false
    private val worker = Thread({ while(!closed) { try {
        val item = queue.take();processing = true
        try { consume(item); processed.incrementAndGet() } catch(_: Throwable) { failed.incrementAndGet() } finally { processing = false }
    } catch(_: InterruptedException) { if(closed) break } } }, "hukori-system-events").apply { isDaemon = true; start() }
    fun offer(item: T): Boolean = if(closed || !queue.offer(item)) { overflow.incrementAndGet();false } else { accepted.incrementAndGet();true }
    fun isIdle() = queue.isEmpty() && !processing
    override fun close() { closed = true;worker.interrupt();queue.clear() }
    fun awaitClosed(timeoutMs: Long): Boolean { worker.join(timeoutMs);return !worker.isAlive }
}
