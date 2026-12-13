package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.UUID

@Serializable enum class StopScope { CURRENT, PARENT, ROOT }
@Serializable data class WaitUntilSpec(
    val condition: FlowCondition = FlowCondition(),
    val wakeEvents: List<TriggerInstance> = emptyList(),
    val timeoutMs: String = "",
    val quitEnabled: Boolean = false,
    val quitEvents: List<TriggerInstance> = emptyList(),
    val quitCondition: FlowCondition = FlowCondition(),
)

/** Engine control is deliberately separate from ordinary failures and If/Switch dispatch. */
object ControlCapabilities {
    const val STOP = "flow.stop"
    const val WAIT = "flow.wait_until"
    const val RULE_ENABLED = "rule.enabled.match"
    const val MIN_RUNTIME_VERSION = 58
    val actions = setOf(STOP, WAIT)
    val conditions = setOf(RULE_ENABLED)
    val providers = actions + conditions
    fun providerOf(node: ScriptNode) = node.provider.takeIf { it in providers }
        ?: node.component?.id?.removePrefix("builtin.action.")?.removePrefix("builtin.")?.takeIf { it in providers }.orEmpty()
    fun values(node: ScriptNode) = node.configuration + node.boundParameters + node.component?.arguments.orEmpty()
    fun text(node: ScriptNode, key: String, default: String = "") =
        (values(node)[key] as? JsonPrimitive)?.content ?: default
    fun stopScope(node: ScriptNode): StopScope = StopScope.valueOf(text(node, "scope", "CURRENT"))
    fun hasWaitSpec(node: ScriptNode): Boolean = values(node)["spec"]?.let {
        it !is JsonPrimitive || !it.isString || it.content.isNotBlank()
    } == true
    fun parseWait(node: ScriptNode): WaitUntilSpec {
        val raw = values(node)["spec"] ?: return WaitUntilSpec()
        val text = if (raw is JsonPrimitive && raw.isString) raw.content else raw.toString()
        if (text.isBlank()) return WaitUntilSpec()
        require(text.length <= 2 * 1024 * 1024) { "等待配置过大" }
        DictionaryValues.checkJsonDepth(text, 128)
        return Wire.json.decodeFromString<WaitUntilSpec>(text)
    }
    fun withWait(node: ScriptNode, spec: WaitUntilSpec): ScriptNode {
        val config = mapOf("spec" to Wire.json.encodeToJsonElement(spec))
        val ref = node.component
        // A resolved custom component can keep its entire WAIT in the body without exposing
        // a public spec parameter. Traversal must update that body, not invent an argument.
        val argumentSpec = ref != null && (ref.id == "builtin.action.$WAIT" ||
            "spec" in ref.arguments || "spec" in node.boundParameters)
        return if (argumentSpec) node.copy(component = requireNotNull(ref).copy(
            arguments = ref.arguments + ("spec" to JsonPrimitive(Wire.json.encodeToString(spec)))))
        else node.copy(configuration = node.configuration + config, boundParameters = node.boundParameters - "spec")
    }
    fun events(node: ScriptNode): List<TriggerInstance> = if (providerOf(node) == WAIT)
        parseWait(node).let { it.wakeEvents + if (it.quitEnabled) it.quitEvents else emptyList() } else emptyList()
    fun allEvents(node: ScriptNode): List<TriggerInstance> = if (providerOf(node) == WAIT)
        parseWait(node).let { it.wakeEvents + it.quitEvents } else emptyList()
    /** Catalog references include disabled nodes and optional quit events, just like saved
     * top-level triggers. Runtime publication uses only currently subscribed routing rows. */
    fun allEvents(rule: RuleDefinition): List<TriggerInstance> = rule.triggerInstances() +
        NodeTree.draftWalk(rule.conditions + rule.actions).flatMap { allEvents(it) }
    fun mapEvents(node: ScriptNode, change: (TriggerInstance) -> TriggerInstance): ScriptNode =
        if (providerOf(node) != WAIT || !hasWaitSpec(node)) node else parseWait(node).let { withWait(node, it.copy(wakeEvents = it.wakeEvents.map(change), quitEvents = it.quitEvents.map(change))) }
    fun active(group: FlowCondition): Boolean = group.node?.enabled ?: group.children.any(::active)
    /** Execution domains preserve the underlying condition dependencies and event sources. */
    fun conditionNodes(group: FlowCondition): List<ScriptNode> =
        NodeTree.executable(FlowCapabilities.conditions(group)).filter { ExecutionDomains.providerOf(it) !in ExecutionDomains.providers }
    fun observable(node: ScriptNode): Boolean {
        val provider=node.provider.ifEmpty { node.component?.id?.removePrefix("builtin.action.")?.removePrefix("builtin.").orEmpty() }
        return provider in VariableCapabilities.conditions || provider==RULE_ENABLED ||
            provider in StateConditions.providers || provider in ConnectivityCapabilities.conditions
    }
    fun validate(node: ScriptNode, template: Boolean = values(node).isEmpty()) {
        when (providerOf(node)) {
            STOP -> { require(values(node).keys.all { it == "scope" }); stopScope(node) }
            RULE_ENABLED -> {
                require(values(node).keys.all { it in setOf("ruleId", "state") }) { "未知自动指令状态参数" }
                require(text(node, "state", "ON") in setOf("ON", "OFF")) { "开关状态无效" }
                val id = text(node, "ruleId")
                require(id.length <= 8192 && (template || id.isNotBlank())) { "请选择自动指令" }
            }
            WAIT -> {
                require(values(node).keys.all { it == "spec" }) { "未知等待参数" }
                val spec = parseWait(node)
                val ids = HashSet<String>()
                fun group(g: FlowCondition, depth: Int) {
                    require(depth <= 16 && ids.size < 512 && g.id.isNotBlank() && ids.add(g.id)) { "等待条件过深或 ID 重复" }
                    require(g.children.size <= 64 && (g.node == null || g.children.isEmpty())) { "等待条件结构无效" }
                    g.children.forEach { group(it, depth + 1) }
                }
                group(spec.condition, 0); group(spec.quitCondition, 0)
                require(template || !node.enabled || active(spec.condition)) { "需要至少一个启用的等待条件" }
                require(spec.timeoutMs.length <= 8192) { "等待时长过长" }
                if (spec.timeoutMs.isNotBlank() && !InputReferences.mayDeferValidation(spec.timeoutMs)) timeout(spec.timeoutMs)
                val events = spec.wakeEvents + spec.quitEvents
                require(events.size <= 32 && events.map { it.id }.let { it.all(String::isNotBlank) && it.distinct().size == it.size }) { "等待事件最多 32 项，且 ID 不能重复" }
                events.forEach {
                    require(it.note.length <= 8192)
                    require(it.spec.hook?.mode != HookMode.MUTATE) { "等待事件只观察发生情况，请将方法 Hook 改为观察模式" }
                    if (it.component == null) CapabilityRules.validateTrigger(it.spec)
                }
                // A custom component's provider is only known after resolution. Validate its
                // actual source in EventConditionWaiter rather than rejecting an observable
                // native condition merely because it was packaged as a component.
                if(!template && node.enabled) require(conditionNodes(spec.condition).all {
                    observable(it) || it.provider.isEmpty() && it.component?.id?.startsWith("builtin.") == false
                } || spec.wakeEvents.any { it.enabled }) {
                    "脚本或不可观察的条件需要配置补充事件，等待不会轮询"
                }
                require(!spec.quitEnabled || template || spec.quitEvents.any { it.enabled }) { "开启提前退出后需要至少一个启用的退出事件" }
            }
        }
    }
    fun timeout(text: String): Long = if (text.isBlank()) 0 else
        requireNotNull(text.toLongOrNull()?.takeIf { it in 1..31536000000L }) { "等待超时需要 1 至 31536000000 毫秒，留空不限时" }
    fun freshWait(node: ScriptNode): ScriptNode {
        if (!hasWaitSpec(node)) return node
        val s = parseWait(node)
        val ids = HashMap<String, String>()
        fun fresh(id: String) = UUID.randomUUID().toString().also { ids[id] = it }
        fun group(g: FlowCondition): FlowCondition = g.copy(id = fresh(g.id), children = g.children.map(::group))
        val next = s.copy(condition = group(s.condition), quitCondition = group(s.quitCondition),
            wakeEvents = s.wakeEvents.map { it.copy(id = fresh(it.id)) }, quitEvents = s.quitEvents.map { it.copy(id = fresh(it.id)) })
        val names = node.editor.collections.mapKeys { (path, _) -> path.split('/').joinToString("/") { ids[it] ?: it } }
        return withWait(node.copy(editor = node.editor.copy(collections = names)), next)
    }
    val definitions by lazy {
        listOf(
            CapabilityDefinition(id = "builtin.action.$STOP", name = "停止执行后续动作", category = "流程控制", icon = "material:StopCircle",
                description = "停止指定动作组或整条执行链，并取消该范围内未完成的任务。", parameters = listOf(ParameterField("scope", "停止范围", ParameterType.CHOICE,
                    defaultValue = JsonPrimitive("CURRENT"), choices = StopScope.entries.map { it.name })), script = ScriptNode(provider = STOP), createdAt = 0),
            CapabilityDefinition(id = "builtin.action.$WAIT", name = "直到条件满足", category = "流程控制", icon = "material:HourglassEmpty",
                description = "订阅相关状态与事件，条件满足后继续；默认不限时。", parameters = listOf(ParameterField("spec", "等待配置", required = false, multiline = true, defaultValue = JsonPrimitive(""))), script = ScriptNode(provider = WAIT), createdAt = 0,
                outputs = "result：reason、elapsedMs、event；只有 MATCHED 正常继续，超时或提前退出结束本次执行"),
            CapabilityDefinition(id = "builtin.$RULE_ENABLED", kind = CapabilityKind.CONDITION, name = "自动指令开关状态", category = "指令", icon = "material:ToggleOn",
                description = "判断指定自动指令保存的启用状态。指令不存在时报告错误。", parameters = listOf(
                    ParameterField("ruleId", "自动指令 ID"), ParameterField("state", "开关状态", ParameterType.CHOICE, defaultValue = JsonPrimitive("ON"), choices = listOf("ON", "OFF"))),
                script = ScriptNode(provider = RULE_ENABLED), createdAt = 0, outputs = "result：Boolean，启用状态是否匹配")
        )
    }
}
