package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

private fun NodeEditSession.flow(node:ScriptNode,spec:FlowSpec) { if(!closed)child.update(child.working.value.updateNode(CapabilityKind.ACTION,node.id) { it.copy(node=FlowCapabilities.withSpec(node,spec)) }) }
internal fun FlowExecution.label()=if(this==FlowExecution.SEQUENTIAL)"顺序执行" else "并发执行"
internal fun FlowOperator.label()=when(this) {
    FlowOperator.EQUAL->"等于";FlowOperator.ONE_OF->"多值之一";FlowOperator.GREATER->"大于";FlowOperator.GREATER_EQUAL->"大于或等于"
    FlowOperator.LESS->"小于";FlowOperator.LESS_EQUAL->"小于或等于";FlowOperator.RANGE->"数值区间（含边界）"
    FlowOperator.CONTAINS->"文本包含";FlowOperator.REGEX_CONTAINS->"正则包含";FlowOperator.REGEX_FULL->"正则全匹配"
}
private enum class FlowValueMode(val label: String) {
    TEXT("文本"), NUMBER("数字"), BOOLEAN("布尔"), JSON("列表 / JSON")
}

private fun inferFlowValueMode(value: JsonElement): FlowValueMode = when {
    value is JsonArray || value is JsonObject -> FlowValueMode.JSON
    value is JsonPrimitive && !value.isString && value.booleanOrNull != null -> FlowValueMode.BOOLEAN
    value is JsonPrimitive && !value.isString && (value.longOrNull != null || value.doubleOrNull != null) -> FlowValueMode.NUMBER
    else -> FlowValueMode.TEXT
}

@Composable internal fun FlowValueInput(title:String,value:JsonElement,fieldKey:String=title,change:(JsonElement)->Unit) {
    var mode by remember(fieldKey) { mutableStateOf(inferFlowValueMode(value)) }
    val initialText = when {
        value == JsonNull -> ""
        value is JsonPrimitive && value.isString -> value.content
        else -> value.toString()
    }
    var buffer by remember(fieldKey) { mutableStateOf(initialText) }
    LaunchedEffect(value) {
        val external = when {
            value == JsonNull -> ""
            value is JsonPrimitive && value.isString -> value.content
            else -> value.toString()
        }
        val currentParsed = when (mode) {
            FlowValueMode.TEXT -> JsonPrimitive(buffer)
            FlowValueMode.NUMBER -> buffer.trim().toLongOrNull()?.let(::JsonPrimitive)
                ?: buffer.trim().toDoubleOrNull()?.let(::JsonPrimitive)
                ?: JsonPrimitive(buffer)
            FlowValueMode.BOOLEAN -> buffer.trim().lowercase().toBooleanStrictOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(buffer)
            FlowValueMode.JSON -> runCatching { Wire.json.parseToJsonElement(buffer) }.getOrElse { JsonPrimitive(buffer) }
        }
        if (currentParsed != value && external != buffer) {
            buffer = external
            mode = inferFlowValueMode(value)
        }
    }
    val validationError = remember(mode, buffer) {
        val trimmed = buffer.trim()
        val hasReference = trimmed.contains('{') || trimmed.contains("globalVarOf$") || trimmed.contains("argOf$") || trimmed.contains("localVarOf$")
        if (trimmed.isEmpty() || hasReference) ""
        else when (mode) {
            FlowValueMode.TEXT, FlowValueMode.BOOLEAN -> ""
            FlowValueMode.NUMBER -> if (trimmed.toLongOrNull() == null && trimmed.toDoubleOrNull() == null) "请输入有效数字或变量引用" else ""
            FlowValueMode.JSON -> if (runCatching { Wire.json.parseToJsonElement(trimmed) }.isFailure) "JSON 格式无效，例如 [\"A\", \"B\"]" else ""
        }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FlowValueMode.entries.forEach { option ->
                val selected = option == mode
                Box(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (selected) MiuixTheme.colorScheme.primaryContainer else MiuixTheme.colorScheme.surfaceContainerHigh)
                        .clickable {
                            mode = option
                            when (option) {
                                FlowValueMode.TEXT -> change(JsonPrimitive(buffer))
                                FlowValueMode.NUMBER -> {
                                    val parsed = buffer.trim().toLongOrNull()?.let(::JsonPrimitive)
                                        ?: buffer.trim().toDoubleOrNull()?.let(::JsonPrimitive)
                                    if (parsed != null) change(parsed)
                                }
                                FlowValueMode.BOOLEAN -> {
                                    val boolVal = buffer.trim().equals("true", ignoreCase = true)
                                    buffer = boolVal.toString()
                                    change(JsonPrimitive(boolVal))
                                }
                                FlowValueMode.JSON -> {
                                    runCatching { Wire.json.parseToJsonElement(buffer.trim()) }.getOrNull()?.let(change)
                                }
                            }
                        }
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = option.label,
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (selected) MiuixTheme.colorScheme.onPrimaryContainer else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
        if (mode == FlowValueMode.BOOLEAN) {
            FormPreferences {
                CapabilityChoice(
                    label = title,
                    selected = if (buffer.trim().equals("true", ignoreCase = true)) "true" else "false",
                    values = listOf("true", "false"),
                    valueLabel = { if (it == "true") "真 (true)" else "假 (false)" },
                ) { next ->
                    buffer = next
                    change(JsonPrimitive(next == "true"))
                }
            }
        } else {
            EditorField(title, buffer, reference = true, referenceKey = fieldKey) { raw ->
                buffer = raw
                when (mode) {
                    FlowValueMode.TEXT -> change(JsonPrimitive(raw))
                    FlowValueMode.NUMBER -> {
                        val trimmed = raw.trim()
                        val parsed = trimmed.toLongOrNull()?.let(::JsonPrimitive)
                            ?: trimmed.toDoubleOrNull()?.let(::JsonPrimitive)
                            ?: JsonPrimitive(raw)
                        change(parsed)
                    }
                    FlowValueMode.JSON -> {
                        val parsed = runCatching { Wire.json.parseToJsonElement(raw.trim()) }.getOrElse { JsonPrimitive(raw) }
                        change(parsed)
                    }
                    FlowValueMode.BOOLEAN -> change(JsonPrimitive(raw.trim().equals("true", ignoreCase = true)))
                }
            }
        }
        com.hewei.hukori.ui.design.HukoriReveal(validationError.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) {
            HintText(validationError, true)
        }
    }
}

@Composable internal fun FlowOverview(vm:HukoriViewModel,edit:NodeEditSession,node:ScriptNode) {
    val spec=FlowCapabilities.parse(node)
    val isIf=node.provider==FlowCapabilities.IF
    FormBlocks(Modifier.testTag("flow_overview")) {
        if(node.provider==FlowCapabilities.APPLICATION_SET) {
            ApplicationSetChoiceField(vm,spec.applicationSetId) { edit.flow(node,spec.copy(applicationSetId=it)) }
            val branch=spec.branches.single()
            NodeCollectionLink(vm,node.id,"branches/${branch.id}/block/actions","每个应用的动作",branch.block.actions.size)
        } else {
            if (!isIf) {
            FormPreferences {
                val modes=listOf(FlowMode.CONDITIONS,FlowMode.VALUE)
                CapabilityChoice("匹配方式",spec.mode.name,modes.map{it.name},{mode->when(FlowMode.valueOf(mode)) {
                    FlowMode.CONDITIONS->"按条件";FlowMode.VALUE->"按值";FlowMode.APPLICATION_SET->error("应用集遍历使用独立流程")
                }}) { edit.flow(node,spec.copy(mode=FlowMode.valueOf(it))) }
                CapabilityChoice("命中策略",spec.policy.name,FlowPolicy.entries.map{it.name},{if(it=="FIRST")"首个命中" else "多个命中"}) { edit.flow(node,spec.copy(policy=FlowPolicy.valueOf(it))) }
            }
            com.hewei.hukori.ui.design.HukoriReveal(spec.mode==FlowMode.VALUE, scene = HukoriDisclosureScene.FormSection) { FormBlocks {
                FlowValueInput("匹配值",spec.selector) { edit.flow(node,spec.copy(selector=it)) }
                HintText("入口值只读取一次。普通文字为文本，数字、布尔和 JSON 保留类型；数字文本可加双引号。支持变量引用。")
            } }
            }
            NodeCollectionLink(vm,node.id,"branches","分支",spec.branches.size)
            com.hewei.hukori.ui.design.HukoriFormSwap(spec.fallback,contentKey={it!=null}) { fallback ->
            if(fallback==null) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
                    EditorIcon("Add",if(isIf)"添加否则" else "添加默认分支",click={edit.flow(node,spec.copy(fallback=FlowBlock()))})
                }
            } else FormBlocks {
                NodeCollectionLink(vm,node.id,"fallback/actions",if(isIf)"否则" else "默认分支",fallback.actions.size)
                FormPreferences { CapabilityChoice("默认分支执行方式",fallback.execution.name,FlowExecution.entries.map{it.name},{FlowExecution.valueOf(it).label()}) {
                    edit.flow(node,spec.copy(fallback=fallback.copy(execution=FlowExecution.valueOf(it))))
                } }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
                    EditorIcon("Delete","删除默认分支",click={edit.flow(node,spec.copy(fallback=null))})
                }
            }
            }
        }
    }
}

@Composable internal fun FlowBranchFields(vm:HukoriViewModel,edit:NodeEditSession,node:ScriptNode,id:String) {
    val spec=FlowCapabilities.parse(node)
    val isIf=node.provider==FlowCapabilities.IF
    val branch=spec.branches.find{it.id==id}
    if(id!="default" && branch==null){HintText("分支已移除",true);return}
    fun update(b:FlowBranch) { edit.flow(node,spec.copy(branches=spec.branches.map{if(it.id==id)b else it})) }
    val block=if(id=="default")requireNotNull(spec.fallback) else requireNotNull(branch).block
    fun updateBlock(value:FlowBlock) { if(branch==null)edit.flow(node,spec.copy(fallback=value))else update(branch.copy(block=value)) }
    FormBlocks(Modifier.testTag("flow_branch_editor")) {
        HintText("${FlowCapabilities.title(node.provider)} › ${branch?.name?.ifBlank{"分支"} ?: "默认分支"}")
        if(branch!=null) {
            FormPreferences {
                FormSwitchPreference(title="启用分支",checked=branch.enabled,onCheckedChange={update(branch.copy(enabled=it))})
                if(!isIf && spec.policy==FlowPolicy.ALL)FormSwitchPreference(title="命中后停止后续判断",checked=branch.stopAfterMatch,onCheckedChange={update(branch.copy(stopAfterMatch=it))})
            }
            if(isIf || spec.mode==FlowMode.CONDITIONS)FormBlocks {
                FormPreferences {
                    CapabilityChoice("条件组合方式",branch.condition.mode.name,ConditionMode.entries.map{it.name},{if(it=="ALL")"全部满足" else "任一满足"}){update(branch.copy(condition=branch.condition.copy(mode=ConditionMode.valueOf(it))))}
                    FormSwitchPreference(title="组合取反",checked=branch.condition.invert,onCheckedChange={update(branch.copy(condition=branch.condition.copy(invert=it)))})
                }
                if(branch.condition.node!=null) {
                    val open=LocalNodeNavigate.current
                    CollectionLink("配置条件",1,open={open(Route.CapabilityInstance(edit.key,requireNotNull(branch.condition.node).id,CapabilityKind.CONDITION))})
                } else NodeCollectionLink(vm,node.id,"branches/${branch.id}/condition/children","条件",branch.condition.children.size)
            }
            else FormSection("匹配条件",initial=true,collapsible=false) { FormBlocks {
                FormPreferences { CapabilityChoice("比较方式",branch.match.operator.name,FlowOperator.entries.map{it.name},{FlowOperator.valueOf(it).label()}){update(branch.copy(match=branch.match.copy(operator=FlowOperator.valueOf(it))))} }
                FormFields {
                    com.hewei.hukori.ui.design.HukoriFormSwap(branch.match.operator==FlowOperator.ONE_OF){array->
                        FlowValueInput(if(array)"匹配值数组" else "比较值",branch.match.value){update(branch.copy(match=branch.match.copy(value=it)))}
                    }
                    com.hewei.hukori.ui.design.HukoriReveal(branch.match.operator==FlowOperator.RANGE, scene = HukoriDisclosureScene.DependentField) { FlowValueInput("区间上限",branch.match.upper){update(branch.copy(match=branch.match.copy(upper=it)))} }
                }
                HintText("文本可直接输入；数字、布尔、null 和 JSON 数组保留类型。支持变量引用。")
            } }
        }
        FormPreferences {
            CapabilityChoice("执行方式",block.execution.name,FlowExecution.entries.map{it.name},{FlowExecution.valueOf(it).label()}){updateBlock(block.copy(execution=FlowExecution.valueOf(it)))}
        }
        FlowExecutionHelp(block.execution)
        NodeCollectionLink(vm,node.id,if(branch==null)"fallback/actions" else "branches/${branch.id}/block/actions","执行动作",block.actions.size)
    }
}

@Composable internal fun FlowExecutionHelp(execution: FlowExecution) {
    InlineHelpText(execution == FlowExecution.PARALLEL, "动作读取同一入口快照；结果按列表顺序合并，同名值以后面的动作为准。全局变量与外部操作仍为共享状态。")
}

/** Saved legacy routes resume at their stable owning collection. */
@Composable internal fun FlowOrderPage(vm:HukoriViewModel,route:Route.FlowOrder,back:()->Unit,open:(Route)->Unit={}) {
    // Conditions used group IDs but no ancestor address. Returning to branches avoids guessing it.
    val address=when {
        route.collection=="branches" || route.collection=="conditions" -> "branches"
        route.branchId=="default" -> "fallback/actions"
        else -> "branches/${route.branchId}/block/actions"
    }
    LegacyCollectionPage(vm,route.editKey,route.nodeId,address,if(address=="branches")"分支" else "动作",back,open)
}
