package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.hewei.hukori.ui.design.LocalHukoriContentActive
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.ArrowPreference
import kotlinx.coroutines.CancellationException
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.HukoriFormSwap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

@Composable internal fun ControlCapabilityFields(vm: HukoriViewModel, node: ScriptNode, change: (ScriptNode) -> Unit) {
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun text(key: String, value: String) {
        if (!alive || !active) return
        val values = mapOf(key to JsonPrimitive(value))
        val component = node.component
        change(if (component != null) node.copy(component = component.copy(arguments = component.arguments + values))
            else node.copy(configuration = node.configuration + values, boundParameters = node.boundParameters - key))
    }
    when (ControlCapabilities.providerOf(node)) {
        ControlCapabilities.STOP -> {
            FormPreferences {
                CapabilityChoice("停止范围", ControlCapabilities.text(node, "scope", "CURRENT"), StopScope.entries.map { it.name }, {
                    when (it) { "CURRENT" -> "当前动作组"; "PARENT" -> "上一层动作组"; else -> "整条执行链" }
                }) { text("scope", it) }
            }
            HintText("取消所选范围内尚未完成的动作；已经执行的系统效果不会撤销。根层的上一层即整条执行链。")
        }
        ControlCapabilities.RULE_ENABLED -> {
            var rules by remember { mutableStateOf(emptyMap<String, String>()) }
            var error by remember { mutableStateOf("") }
            var loading by remember { mutableStateOf(true) }
            var selecting by rememberSaveable { mutableStateOf(false) }
            val generation by vm.repo.generation.collectAsState()
            LaunchedEffect(generation) {
                loading = true
                try { rules = withContext(Dispatchers.IO) { vm.repo.allCards(2).associate { it.id to it.name } }; error = "" }
                catch (e: Exception) { if(e is CancellationException)throw e;error = e.message ?: "自动指令列表读取失败" }
                finally { loading = false }
            }
            FormPreferences {
                val selected = ControlCapabilities.text(node, "ruleId")
                PreferenceSurface { ArrowPreference(title = "自动指令", summary = rules[selected] ?: selected.ifBlank { "选择自动指令" },
                    onClick = { if(alive && active) selecting = true }) }
                CapabilityChoice("开关状态", ControlCapabilities.text(node, "state", "ON"), listOf("ON", "OFF"), { if (it == "ON") "已启用" else "已停用" }) { text("state", it) }
            }
            RuleSwitchPicker(selecting, rules, loading, error, { selecting = false }) { id ->
                text("ruleId", id); selecting = false
            }
            EditorField("自动指令 ID / 引用", ControlCapabilities.text(node, "ruleId"), reference = true, referenceKey = "rule-state.${node.id}.ruleId") { text("ruleId", it) }
            HintText("判断保存的启用开关。目标指令不存在时报告错误。")
            HukoriReveal(error.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error, true) }
        }
        ControlCapabilities.WAIT -> {
            val spec = ControlCapabilities.parseWait(node)
            fun set(next: WaitUntilSpec) { if(alive && active) change(ControlCapabilities.withWait(node, next)) }
            WaitConditionGroup(vm, node, "condition", "等待条件", spec.condition) { set(spec.copy(condition = it)) }
            EditorField("超时（毫秒，留空不限时）", spec.timeoutMs, reference = true, referenceKey = "wait.${node.id}.timeout") { set(spec.copy(timeoutMs = it)) }
            NodeCollectionLink(vm, node.id, "wakeEvents", "补充事件", spec.wakeEvents.size)
            HintText("条件满足时继续。内置状态自动监听变化；脚本等无法自动监听的条件需要补充事件。超时结束本次执行。")
            FormPreferences { FormSwitchPreference(title = "提前退出", checked = spec.quitEnabled, onCheckedChange = { set(spec.copy(quitEnabled = it)) }) }
            HukoriReveal(spec.quitEnabled, scene = HukoriDisclosureScene.FormSection, modifier = Modifier.testTag("wait_quit_fields")) { FormBlocks {
                NodeCollectionLink(vm, node.id, "quitEvents", "退出事件", spec.quitEvents.size)
                WaitConditionGroup(vm, node, "quitCondition", "退出条件", spec.quitCondition) { set(spec.copy(quitCondition = it)) }
                HintText("退出事件发生且退出条件满足时，结束本次执行。退出条件留空表示不作限制。")
            } }
        }
    }
}

@Composable private fun RuleSwitchPicker(show: Boolean, rules: Map<String, String>, loading: Boolean, error: String,
    dismiss: () -> Unit, select: (String) -> Unit) {
    var query by rememberSaveable(show) { mutableStateOf("") }
    var expanded by rememberSaveable(show) { mutableStateOf(false) }
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val active by rememberUpdatedState(show && LocalEntryActive.current && LocalHukoriContentActive.current)
    val matches = remember(rules, query) { rules.entries.filter { it.value.contains(query, true) || it.key == query } }
    val phase=when {
        loading && rules.isEmpty() -> "loading"
        error.isNotEmpty() && rules.isEmpty() -> "error"
        matches.isEmpty() -> "empty"
        else -> "results"
    }
    FormDialog(show = show, title = "选择自动指令", scrollHeader = true, onDismissRequest = dismiss) {
        FormDialogCandidateBody(actions = { TextButton("取消", dismiss, Modifier.fillMaxWidth()) }, heading = {
            AppSearchBar(query, { if(alive && active) query = it }, expanded, { if(alive && active) expanded = it },
                "搜索自动指令", {}, { if(alive && active) { query = ""; expanded = false } })
        }) {
            HukoriFormSwap(phase, animateHeight = false) { shown ->
                val contentActive=LocalHukoriContentActive.current
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { when(shown) {
                    "loading" -> InfiniteProgressIndicator()
                    "error" -> HintText(error, true)
                    "empty" -> HintText(if(rules.isEmpty()) "暂无自动指令" else "没有匹配的自动指令")
                    else -> LazyColumn(Modifier.fillMaxSize()) {
                        items(matches, key = { it.key }) { row ->
                            PreferenceSurface { BasicComponent(title = row.value, onClick = { if(alive && active && contentActive) select(row.key) }) }
                        }
                    }
                } }
            }
        }
    }
}

@Composable private fun WaitConditionGroup(vm: HukoriViewModel, node: ScriptNode, address: String, title: String,
    group: FlowCondition, change: (FlowCondition) -> Unit) {
    // Legacy/imported single predicates remain editable; adding a group preserves the predicate.
    val leaf = group.node
    val navigate = LocalNodeNavigate.current
    val edit = LocalNodeEditKey.current
    if (leaf != null) {
        CollectionLink(title, 1) { navigate(Route.CapabilityInstance(edit, leaf.id, CapabilityKind.CONDITION)) }
        FormPreferences {
            CapabilityChoice("组合方式", "SINGLE", listOf("SINGLE", "ALL", "ANY"), { when (it) { "SINGLE" -> "单个条件"; "ALL" -> "全部满足"; else -> "任一满足" } }) {
                if (it != "SINGLE") change(group.copy(node = null, mode = ConditionMode.valueOf(it), children = listOf(FlowCondition(node = leaf))))
            }
        }
    } else {
        FormPreferences {
            CapabilityChoice("${title}组合", group.mode.name, ConditionMode.entries.map { it.name }, { if (it == "ALL") "全部满足" else "任一满足" }) { change(group.copy(mode = ConditionMode.valueOf(it))) }
            FormSwitchPreference(title = "组合取反", checked = group.invert, onCheckedChange = { change(group.copy(invert = it)) })
        }
        NodeCollectionLink(vm, node.id, "$address/children", title, group.children.size)
    }
}
