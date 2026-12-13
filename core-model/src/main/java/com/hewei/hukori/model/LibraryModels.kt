package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class CommandCollection(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val command: Boolean,
    val description: String = "",
    val icon: String = "miuix:Folder",
    val color: String = "blue",
    val order: Long = System.currentTimeMillis(),
)

private fun duplicateNode(node:ScriptNode):ScriptNode = NodeTree.newInstance(node)
fun RuleDefinition.duplicate(asCommand: Boolean = isCommand): RuleDefinition = copy(
    commandParameters=commandParameters.mapValues{VariableValues.durable(it.value)},
    id = UUID.randomUUID().toString(), name = "${name.take(122)} · 副本", pinned = false,
    enabled = false, automatic = !asCommand, hook = if (asCommand) null else hook,
    triggers = if(asCommand) emptyList() else triggers?.map { it.copy(id = UUID.randomUUID().toString()) },
    order = System.currentTimeMillis(), createdAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis(),
    group = if (asCommand != isCommand) "" else group,
    conditions = if(asCommand) emptyList() else conditions.map(::duplicateNode),
    actions = actions.map(::duplicateNode),
)

fun RunStatus.displayName(): String = when (this) {
    RunStatus.RUNNING -> "运行中"
    RunStatus.SUCCESS -> "已完成"
    RunStatus.NOT_MATCHED -> "条件未满足"
    RunStatus.FAILED -> "运行失败"
    RunStatus.CANCELLED -> "已取消"
    RunStatus.TIMED_OUT -> "已超时"
    RunStatus.UNAVAILABLE -> "状态未知"
    RunStatus.SKIPPED -> "已跳过"
}

/** The shared normalization boundary for imports, recovery and committed command content. */
fun RuleDefinition.commandContent(): RuleDefinition = if (isCommand) copy(
    hook = null, triggers = emptyList(), conditions = emptyList(), automatic = false,
    conditionMode = ConditionMode.ALL,
) else this

fun HookExpression.canonical(): HookExpression = copy(editor = editor.canonical())

fun HookSpec.canonical(): HookSpec = copy(expressions = expressions.map(HookExpression::canonical))

fun TriggerInstance.canonical(): TriggerInstance = copy(
    spec = spec.copy(hook = spec.hook?.canonical()),
    editor = editor.canonical(),
)

private fun FlowCondition.canonical(): FlowCondition = copy(
    node = node?.canonical(),
    children = children.map(FlowCondition::canonical),
    editor = editor.canonical(),
)

private fun FlowBranch.canonical(): FlowBranch = copy(
    condition = condition.canonical(),
    block = block.copy(actions = block.actions.map(ScriptNode::canonical)),
)

fun ScriptNode.canonical(): ScriptNode {
    val mapped = NodeTree.map(this) { current ->
        current.copy(editor = current.editor.canonical())
    }
    return if (mapped.component == null && mapped.provider in FlowCapabilities.providers) {
        runCatching {
            val spec = FlowCapabilities.parse(mapped).let { parsed ->
                parsed.copy(
                    branches = parsed.branches.map(FlowBranch::canonical),
                    fallback = parsed.fallback?.let { fb -> fb.copy(actions = fb.actions.map(ScriptNode::canonical)) },
                )
            }
            FlowCapabilities.withSpec(mapped, spec)
        }.getOrDefault(mapped)
    } else mapped
}

fun NodeFragment.canonical(): NodeFragment = copy(
    node = node?.canonical(),
    trigger = trigger?.canonical(),
)

/** Semantic equality form for dirty-state checks so add-then-delete or reverted edits do not prompt to save. */
fun RuleDefinition.canonicalEditContent(): RuleDefinition {
    val cmd = isCommand
    val normalized = commandContent()
    val canonicalTriggers = if (cmd) emptyList() else normalized.triggerInstances().map(TriggerInstance::canonical)
    return normalized.copy(
        updatedAt = 0,
        automatic = !cmd,
        hook = null,
        triggers = canonicalTriggers,
        conditions = normalized.conditions.map(ScriptNode::canonical),
        actions = normalized.actions.map(ScriptNode::canonical),
        editor = normalized.editor.canonical(),
    )
}

fun newCommandDefinition(command: Boolean) = RuleDefinition(
    name = "", hook = null, triggers = emptyList(), automatic = !command,
    conditions = emptyList(), actions = emptyList(),
)

fun decodeListPreferences(raw: String): ListPreferences {
    val value=Wire.json.decodeFromString<ListPreferences>(raw)
    val legacy="\"libraryVersion\"" !in raw
    return value.copy(sort=if(value.sort=="CUSTOM")"CREATED" else value.sort,
        reverse=if(legacy && value.sort=="UPDATED")true else value.reverse,
        flattened=false, libraryVersion=3)
}
