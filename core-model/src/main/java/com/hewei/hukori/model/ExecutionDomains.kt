package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** Scheduling is independent of executionScope (Android user) and script thread affinity. */
@Serializable data class ExecutionDomainSpec(
    val execution: FlowExecution = FlowExecution.PARALLEL,
    val actions: List<ScriptNode> = emptyList(),
    val condition: FlowCondition = FlowCondition(),
)

object ExecutionDomains {
    const val ACTION = "flow.action_scope"
    const val CONDITION = "flow.condition_scope"
    const val MIN_RUNTIME_VERSION = 54
    val providers = setOf(ACTION, CONDITION)
    fun providerOf(node: ScriptNode): String = node.provider.takeIf { it in providers }
        ?: node.component?.id?.substringAfter("builtin.action.")?.takeIf { it in providers }
        ?: node.component?.id?.substringAfter("builtin.condition.")?.takeIf { it in providers }.orEmpty()
    fun kind(node: ScriptNode) = if (providerOf(node) == CONDITION) CapabilityKind.CONDITION else CapabilityKind.ACTION
    fun config(spec: ExecutionDomainSpec): Map<String, JsonElement> = mapOf("spec" to Wire.json.encodeToJsonElement(spec))
    fun parse(node: ScriptNode): ExecutionDomainSpec {
        val raw = listOf(node.component?.arguments?.get("spec"),node.boundParameters["spec"],node.configuration["spec"]).firstOrNull {
            it!=null && it!=JsonNull && !(it is JsonPrimitive && it.isString && it.content.isBlank())
        } ?: return ExecutionDomainSpec()
        val text = if (raw is JsonPrimitive && raw.isString) raw.content else raw.toString()
        require(text.length <= 2 * 1024 * 1024) { "执行域配置过大" }
        DictionaryValues.checkJsonDepth(text, 128)
        return Wire.json.decodeFromString<ExecutionDomainSpec>(text)
    }
    fun withSpec(node: ScriptNode, spec: ExecutionDomainSpec): ScriptNode = if (node.component != null)
        node.copy(component = node.component.copy(arguments = node.component.arguments + ("spec" to JsonPrimitive(Wire.json.encodeToString(spec)))))
        else node.copy(configuration = node.configuration + config(spec), boundParameters = node.boundParameters - "spec")
    fun validate(node: ScriptNode, spec: ExecutionDomainSpec = parse(node)) {
        require(spec.actions.size <= 64) { "执行域最多 64 个动作" }
        val ids = HashSet<String>()
        fun group(g: FlowCondition, depth: Int): Boolean {
            require(depth <= 16 && ids.size < 512 && g.id.isNotBlank() && ids.add(g.id)) { "执行域条件过深或标识重复" }
            require(g.children.size <= 64 && (g.node == null || g.children.isEmpty())) { "条件组结构无效" }
            return g.node?.enabled ?: g.children.map { group(it, depth + 1) }.any { it }
        }
        val active = group(spec.condition, 0)
        if (kind(node) == CapabilityKind.ACTION) {
            require(spec.condition.node == null && spec.condition.children.isEmpty()) { "动作执行域不能包含条件" }
            require(!node.enabled || spec.actions.any { it.enabled }) { "执行域需要至少一个启用的动作" }
        } else {
            require(spec.actions.isEmpty()) { "条件执行域不能包含动作" }
            require(!node.enabled || active) { "执行域需要至少一个启用的条件" }
        }
    }
    fun summary(node: ScriptNode): String = runCatching {
        val s = parse(node)
        val strategy = if (s.execution == FlowExecution.PARALLEL) "并发 / 等待完成" else "顺序"
        if (kind(node) == CapabilityKind.ACTION) "$strategy / ${s.actions.size} 个动作"
        else "$strategy / ${if(s.condition.mode == ConditionMode.ALL) "全部满足" else "任一满足"} / ${FlowCapabilities.conditions(s.condition).size} 个条件"
    }.getOrDefault(if (kind(node) == CapabilityKind.ACTION) "配置动作组" else "配置条件组")
    val definitions by lazy { providers.map { provider ->
        val kind = if(provider == ACTION) CapabilityKind.ACTION else CapabilityKind.CONDITION
        val label = if (kind == CapabilityKind.ACTION) "动作组" else "条件组"
        CapabilityDefinition(id = "builtin.${kind.name.lowercase()}.$provider", kind = kind, name = label, category = "流程控制",
            description = "组内统一顺序或并发执行，并发等待全部完成；内层分组可独立设置",
            parameters=listOf(ParameterField("spec","${label}配置",defaultValue=JsonNull)),
            keywords = listOf(label, "执行域", "并发", "异步", "同步", "顺序"), icon = "material:AccountTree",
            script = ScriptNode(provider = provider, configuration = config(if(kind==CapabilityKind.ACTION)
                ExecutionDomainSpec(actions=listOf(ScriptNode(language=Language.MVEL,source="null")))
                else ExecutionDomainSpec(condition=FlowCondition(children=listOf(FlowCondition(node=ScriptNode(language=Language.MVEL,source="false"))))))), createdAt = 0)
    } }
}
