@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")
package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*

// Frozen baseline bb5a5831; only the class name and surrounding unrelated code differ.
class BaselineBroadcastRouter(private val extensions: Map<String,TriggerProvider> = emptyMap(), private val inputSource: ((RuleDefinition, TriggerEvent) -> InputReferences.Source)? = null) {
    init { require(extensions.all{it.key==it.value.id && it.key !in Providers.triggers}) }
    data class Subscription(val rule: RuleDefinition, val trigger: TriggerInstance, val references: ((TriggerEvent) -> InputReferences.Source)? = null,
        val telephonyKey: String = java.util.UUID.randomUUID().toString(), val touchIdleKey: String = "") {
        val applicationTargets = ApplicationTargetSelection.from(trigger.spec)
        val contentMatches = TriggerTextMatching.prepare(trigger.spec, references)
        val keyFingerprint = if(trigger.spec.provider in KeyTriggers.ids) KeyTriggers.fingerprint(KeyTriggers.parse(trigger.spec)) else ""
        val fileWatchKey = if(trigger.spec.provider in FileMediaTriggers.files) FileMediaTriggers.watch(trigger.spec).key else null
        val timeKey = if(trigger.spec.provider in TimeTriggers.ids) TimeTriggers.parse(trigger.spec).fingerprint else ""
    }
    data class Plan(val revision: Long, val byKey: Map<String, List<Subscription>>, val providers: Set<String>,
        val broadcastExtras: Map<String, Set<String>>, val settingKeys: Set<String>, val wildcardBroadcastExtras: Set<String>? = null)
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
    fun replace(rules: Collection<RuleDefinition>, revision: Long) {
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
            }?.touchIdleKey ?: java.util.UUID.randomUUID().toString() else "") } }
        val index = HashMap<String, MutableList<Subscription>>()
        val extras = HashMap<String, MutableSet<String>>()
        val settings = HashSet<String>()
        var wildcardExtras: Set<String>? = null
        rows.forEach { row -> val s = row.trigger.spec
            when(s.provider) {
                in KeyTriggers.ids -> index.getOrPut("${s.provider}:${row.rule.id}"){ArrayList()}.add(row)
                in TimeTriggers.ids -> index.getOrPut("${s.provider}:${row.rule.id}:${row.trigger.id}"){ArrayList()}.add(row)
                Providers.BROADCAST -> if(s.broadcast.actions.isEmpty()) {
                    index.getOrPut(s.provider){ArrayList()}.add(row)
                    wildcardExtras = wildcardExtras.orEmpty() + s.broadcast.extras.keys
                } else s.broadcast.actions.forEach { action -> index.getOrPut("${s.provider}:$action"){ArrayList()}.add(row); extras.getOrPut(action){HashSet()}.addAll(s.broadcast.extras.keys) }
                Providers.SETTING -> { val key = "${s.setting.namespace}:${s.setting.key}"; settings.add(key);index.getOrPut("${s.provider}:$key"){ArrayList()}.add(row) }
                else -> { require(s.provider in Providers.triggers || s.provider in extensions){"触发来源不可用：${s.provider}"}; index.getOrPut(s.provider){ArrayList()}.add(row) }
            }
        }
        plan = Plan(revision, index.mapValues { it.value.toList() }, rows.map { it.trigger.spec.provider }.toSet(), extras.mapValues { it.value.toSet() }, settings, wildcardExtras)
    }
    fun candidates(event: TriggerEvent, view: Plan = plan): List<Subscription> {
        val applicationIndex = applicationSets
        val applicationOwners = if (event.provider in ApplicationTriggers.ids || event.provider == ScreenshotTriggers.ID)
            ((event.values["packages"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty() +
                listOfNotNull((event.values["packageName"] as? JsonPrimitive)?.contentOrNull)).filter(String::isNotBlank) else emptyList()
        fun value(key: String) = (event.values[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val key = when(event.provider) { in KeyTriggers.ids -> "${event.provider}:${value("ruleId")}"; in TimeTriggers.ids -> "${event.provider}:${value("ruleId")}:${value("triggerId")}"; Providers.BROADCAST -> "${event.provider}:${value("action")}"; Providers.SETTING -> "${event.provider}:${value("namespace")}:${value("key")}"; else -> event.provider }
        return (view.byKey[key].orEmpty() + if(event.provider == Providers.BROADCAST) view.byKey[event.provider].orEmpty() else emptyList()).distinct().filter { row -> val spec = row.trigger.spec
            row.contentMatches(event) && when(spec.provider) {
                Providers.AUTHENTICATION -> value("method") in spec.authentication.methods && value("result") in spec.authentication.results
                Providers.CREDENTIAL -> value("change") in spec.credential.changes
                Providers.BROADCAST -> (spec.broadcast.senderPackage.isBlank() || value("senderPackage") == spec.broadcast.senderPackage) &&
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
                in ScreenTriggers.ids -> (event.provider != ScreenTriggers.DURATION ||
                    event.values["ruleId"] == JsonPrimitive(row.rule.id) && (event.values["eligibleTriggerIds"] as? JsonArray)?.contains(JsonPrimitive(row.trigger.id)) == true) && ScreenTriggers.matches(spec,event)
                else -> extensions[spec.provider]?.matches(spec,event) ?: false
            }
        }
    }
    private val smsDeliveries = object : LinkedHashMap<String, Boolean>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 4096
    }
    fun dispatch(event: TriggerEvent, view: Plan = plan, run: (RuleDefinition, TriggerEvent) -> Unit) {
        candidates(event, view).groupBy { it.rule.id }.values.forEach { matches ->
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
    private fun valueOrNull(v: JsonElement?) = (v as? JsonPrimitive)?.contentOrNull
}

