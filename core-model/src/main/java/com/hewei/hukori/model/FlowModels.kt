package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.UUID

@Serializable enum class FlowMode { CONDITIONS, VALUE, APPLICATION_SET }
@Serializable enum class FlowPolicy { FIRST, ALL }
@Serializable enum class FlowExecution { SEQUENTIAL, PARALLEL }
@Serializable enum class FlowOperator { EQUAL, ONE_OF, GREATER, GREATER_EQUAL, LESS, LESS_EQUAL, RANGE, CONTAINS, REGEX_CONTAINS, REGEX_FULL }
@Serializable data class FlowCondition(val id: String = UUID.randomUUID().toString(), val node: ScriptNode? = null,
    val children: List<FlowCondition> = emptyList(), val mode: ConditionMode = ConditionMode.ALL, val invert: Boolean = false, val editor: EditorMetadata = EditorMetadata())
@Serializable data class FlowMatch(val operator: FlowOperator = FlowOperator.EQUAL, val value: JsonElement = JsonPrimitive(""), val upper: JsonElement = JsonPrimitive(""))
@Serializable data class FlowBlock(val actions: List<ScriptNode> = emptyList(), val execution: FlowExecution = FlowExecution.SEQUENTIAL)
@Serializable data class FlowBranch(val id: String = UUID.randomUUID().toString(), val name: String = "", val enabled: Boolean = true,
    val condition: FlowCondition = FlowCondition(), val match: FlowMatch = FlowMatch(), val block: FlowBlock = FlowBlock(), val stopAfterMatch: Boolean = false)
@Serializable data class FlowSpec(val mode: FlowMode = FlowMode.CONDITIONS, val policy: FlowPolicy = FlowPolicy.FIRST,
    val selector: JsonElement = JsonPrimitive(""), val branches: List<FlowBranch> = listOf(FlowBranch()), val fallback: FlowBlock? = null,
    val applicationSetId: String = "")

object FlowCapabilities {
    const val IF = "flow.if"
    const val SWITCH = "flow.switch"
    const val APPLICATION_SET = ApplicationSetCapabilities.ITERATE
    const val MIN_RUNTIME_VERSION = 24
    val providers = setOf(IF, SWITCH, APPLICATION_SET)
    fun providerOf(node: ScriptNode): String = node.provider.takeIf { it in providers }
        ?: node.component?.id?.removePrefix("builtin.action.")?.takeIf { it in providers }.orEmpty()
    fun title(provider: String) = when(provider) {
        IF -> "如果 / 就 / 否则"
        SWITCH -> "Switch / Case"
        APPLICATION_SET -> "遍历应用集"
        else -> provider
    }
    private fun template():FlowSpec {
        val condition=FlowCondition(children=listOf(FlowCondition(node=ScriptNode(language=Language.MVEL,source="false"))))
        return FlowSpec(branches=listOf(FlowBranch(condition=condition)))
    }
    val definitions by lazy { providers.map { provider ->
        val spec = if(provider == APPLICATION_SET) FlowSpec(mode=FlowMode.APPLICATION_SET, applicationSetId=ApplicationSetCapabilities.ALL,
            branches=listOf(FlowBranch(id="applications",name="每个应用"))) else template()
        CapabilityDefinition(id="builtin.action.$provider",name=title(provider),category=if(provider==APPLICATION_SET) "应用集" else "流程控制",
            description=when(provider) {
                IF -> "按条件选择 If、Else If 或 Else，支持嵌套与并发动作"
                SWITCH -> "按条件或值匹配分支，支持多个命中、默认分支与并发动作"
                else -> "按当前用户的应用集快照顺序依次执行动作，并提供应用包名、名称、索引和总数上下文"
            },
            keywords=listOf("if","then","else","switch","case","分支","如果","否则","流程","应用集","遍历","循环"),icon="material:AccountTree",
            script=ScriptNode(provider=provider,configuration=config(spec)),createdAt=0)
    } }
    fun config(spec: FlowSpec): Map<String, JsonElement> = mapOf("spec" to Wire.json.encodeToJsonElement(spec))
    fun parse(node: ScriptNode): FlowSpec {
        val raw=(node.configuration + node.boundParameters + node.component?.arguments.orEmpty())["spec"] ?: return FlowSpec()
        val text=if(raw is JsonPrimitive && raw.isString) raw.content else raw.toString()
        require(text.length <= 2*1024*1024) { "分支配置过大" }
        DictionaryValues.checkJsonDepth(text, 128)
        return Wire.json.decodeFromString<FlowSpec>(text)
    }
    fun withSpec(node: ScriptNode, spec: FlowSpec): ScriptNode =
        node.copy(configuration=node.configuration + config(spec), boundParameters=node.boundParameters-"spec")
    fun conditions(group: FlowCondition): List<ScriptNode> = buildList {
        fun visit(g: FlowCondition, depth: Int) { require(depth <= 16) { "条件组合超过 16 层" };g.node?.let(::add);g.children.forEach { visit(it, depth+1) } }
        visit(group,0)
    }
    fun mapConditions(group: FlowCondition, depth:Int=0, transform: (ScriptNode)->ScriptNode): FlowCondition {
        require(depth<=16) { "条件组合超过 16 层" }
        return group.copy(node=group.node?.let(transform),children=group.children.map { mapConditions(it,depth+1,transform) })
    }
    fun validate(node: ScriptNode, spec: FlowSpec = parse(node)) {
        if(providerOf(node)==APPLICATION_SET) {
            require(spec.mode==FlowMode.APPLICATION_SET && ApplicationReference.set(spec.applicationSetId) != null) { "请选择有效应用集" }
            require(spec.branches.size==1 && spec.fallback==null) { "应用集遍历只能包含一个动作列表" }
            val branch=spec.branches.single()
            require(branch.id.isNotBlank() && branch.id!="default" && branch.name.length<=256 && branch.enabled && branch.block.execution==FlowExecution.SEQUENTIAL && branch.block.actions.size<=64) { "应用集遍历动作列表无效" }
            require(branch.condition.node==null && branch.condition.children.isEmpty()) { "应用集遍历不包含分支条件" }
            return
        }
        require(spec.mode!=FlowMode.APPLICATION_SET) { "应用集模式仅适用于遍历应用集" }
        require(spec.branches.size in 1..64) { "需要 1 至 64 个分支" }
        require(spec.branches.map { it.id }.let { it.all { id -> id.isNotBlank() && id!="default" } && it.distinct().size==it.size }) { "分支 ID 无效或重复" }
        val groupIds=HashSet<String>()
        fun group(g: FlowCondition, depth: Int): Boolean {
            require(depth<=16 && groupIds.size<512 && groupIds.add(g.id) && g.id.isNotBlank()) { "条件组合过深或 ID 重复" }
            require(g.children.size<=64 && (g.node==null || g.children.isEmpty())) { "条件组结构无效" }
            val active=g.node?.enabled ?: g.children.map { group(it,depth+1) }.any { it }
            return active
        }
        spec.branches.forEach { b ->
            require(b.name.length<=256 && b.block.actions.size<=64) { "分支名称或动作列表过长" }
            val active=group(b.condition,0)
            if(node.enabled && b.enabled) {
                if(providerOf(node)==IF || spec.mode==FlowMode.CONDITIONS) require(active) { "${b.name.ifBlank { "分支" }}需要至少一个启用的条件" }
                else FlowValues.validate(b.match)
            }
        }
        require((spec.fallback?.actions?.size ?: 0)<=64) { "默认分支最多 64 个动作" }
    }
    fun summary(node: ScriptNode): String = runCatching { val s=parse(node);if(providerOf(node)==APPLICATION_SET) "${s.branches.single().block.actions.size} 个动作 / ${s.applicationSetId.ifBlank { "未选择应用集" }}" else "${s.branches.size} 个分支 / ${if(providerOf(node)==IF || s.policy==FlowPolicy.FIRST) "首个命中" else "多个命中"}${if(s.fallback!=null) " / 含默认分支" else ""}" }.getOrDefault("配置分支")
    fun copyBranch(branch: FlowBranch): FlowBranch {
        fun group(g:FlowCondition):FlowCondition=g.copy(id=UUID.randomUUID().toString(), node=g.node?.let(NodeTree::newInstance), children=g.children.map(::group))
        return branch.copy(id=UUID.randomUUID().toString(),condition=group(branch.condition),block=branch.block.copy(actions=branch.block.actions.map(NodeTree::newInstance)))
    }
}

/** Type-preserving matching. Decimal normalization never passes Int64 through Double. */
object FlowValues {
    fun plain(value: JsonElement): Any? = CapabilityRules.plain(value)
    fun key(value: Any?): Any? = when(value) {
        is Number -> value.toString().toBigDecimal().stripTrailingZeros()
        is String, is Boolean, null -> value
        else -> error("Switch 匹配值必须是文本、数值、布尔或 null")
    }
    fun validate(match: FlowMatch) {
        if(match.value is JsonPrimitive && match.value.isString && InputReferences.mayDeferValidation(match.value.content)) return
        when(match.operator) {
            FlowOperator.REGEX_CONTAINS, FlowOperator.REGEX_FULL -> {
                val text=(match.value as? JsonPrimitive)?.takeIf { it.isString }?.content
                require(text!=null) { "正则需要文本类型" };Regex(text)
            }
            FlowOperator.ONE_OF -> {
                require(match.value is JsonArray && match.value.size in 1..64) { "多值匹配需要 1 至 64 项数组" }
                require(match.value.all { it is JsonPrimitive }) { "多值匹配的每项需要文本、数值、布尔或 null" }
            }
            FlowOperator.EQUAL -> require(match.value is JsonPrimitive) { "等值匹配需要文本、数值、布尔或 null" }
            FlowOperator.GREATER,FlowOperator.GREATER_EQUAL,FlowOperator.LESS,FlowOperator.LESS_EQUAL,FlowOperator.RANGE -> {
                val lower=(match.value as? JsonPrimitive)?.takeUnless{it.isString}?.content?.toBigDecimalOrNull()
                require(lower!=null) { "数值匹配需要数值类型" }
                if(match.operator==FlowOperator.RANGE && !(match.upper is JsonPrimitive && match.upper.isString && InputReferences.mayDeferValidation(match.upper.content))) {
                    val upper=(match.upper as? JsonPrimitive)?.takeUnless{it.isString}?.content?.toBigDecimalOrNull()
                    require(upper!=null && lower<=upper) { "区间需要有效数值且下限不能大于上限" }
                }
            }
            FlowOperator.CONTAINS -> require(match.value is JsonPrimitive && match.value.isString) { "文本包含需要文本类型" }
        }
    }
    fun matches(actual: Any?, match: FlowMatch, expected: Any?, upper: Any?, regex: Regex? = null): Boolean {
        fun number(v:Any?) = (v as? Number)?.toString()?.toBigDecimal() ?: error("数值匹配需要数值类型")
        return when(match.operator) {
            FlowOperator.EQUAL -> key(actual)==key(expected)
            FlowOperator.ONE_OF -> (expected as? List<*> ?: error("多值匹配需要数组")).any { key(actual)==key(it) }
            FlowOperator.GREATER -> number(actual)>number(expected)
            FlowOperator.GREATER_EQUAL -> number(actual)>=number(expected)
            FlowOperator.LESS -> number(actual)<number(expected)
            FlowOperator.LESS_EQUAL -> number(actual)<=number(expected)
            FlowOperator.RANGE -> { val low=number(expected);val high=number(upper);require(low<=high){"区间下限不能大于上限"};number(actual) in low..high }
            FlowOperator.CONTAINS -> (actual as? String ?: error("文本匹配需要文本类型")).contains(expected as? String ?: error("匹配内容需要文本"))
            FlowOperator.REGEX_CONTAINS -> (regex ?: Regex(expected as? String ?: error("正则需要文本"))).containsMatchIn(actual as? String ?: error("正则匹配需要文本"))
            FlowOperator.REGEX_FULL -> (regex ?: Regex(expected as? String ?: error("正则需要文本"))).matches(actual as? String ?: error("正则匹配需要文本"))
        }
    }
}
