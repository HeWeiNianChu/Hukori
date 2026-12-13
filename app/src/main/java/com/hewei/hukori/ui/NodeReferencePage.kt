package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.RuntimeWindowState
import com.hewei.hukori.model.RuntimeWindowQuery
import com.hewei.hukori.model.RuntimeWindows
import com.hewei.hukori.model.DialogCapabilities
import com.hewei.hukori.model.DialogWindowLevel
import com.hewei.hukori.model.Wire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.RadioButton

@Serializable enum class NodeReferenceTopic { WINDOW_TYPES }

/** Read-only help. Navigation stores an identity, never the runtime metadata or a second draft. */
@Composable internal fun NodeReferencePage(vm: HukoriViewModel, route: Route.NodeReference, back: () -> Unit) {
    var edit by remember(route.editKey) { mutableStateOf(vm.repo.edits.nodeEdit(route.editKey)) }
    var restored by remember(route.editKey) { mutableStateOf(edit != null) }
    var loadError by remember(route.editKey) { mutableStateOf("") }
    LaunchedEffect(route.editKey) {
        try {
            if (edit == null) edit = withContext(Dispatchers.IO) { vm.repo.edits.obtainNode(route.editKey) }
            restored = true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { loadError = failure.message ?: "无法恢复编辑会话"; restored = true }
    }
    val session = edit
    val runtime by vm.repo.runtime.collectAsState()
    LaunchedEffect(session, runtime) {
        if (session == null || session.closed) return@LaunchedEffect
        val metadata = withContext(Dispatchers.IO) {
            val query=session.windowReference.value?.query ?: RuntimeWindowQuery(capture=runCatching {
                DialogCapabilities.parse(requireNotNull(session.value.node)).style.capture
            }.getOrDefault(com.hewei.hukori.model.DialogCapture.NONE))
            runCatching { runtime?.takeIf { it.protocolVersion >= RuntimeWindows.MIN_RUNTIME_VERSION }
                ?.getRuntimeWindowState(Wire.json.encodeToString(query))?.let { Wire.json.decodeFromString<RuntimeWindowState>(it) } }.getOrNull()
        }
        if (!session.closed) session.windowReference.value = metadata
    }
    val state = session?.windowReference?.collectAsState()?.value
    val selectedType = remember(session?.value?.node) {
        session?.value?.node?.let { node ->
            runCatching { DialogCapabilities.parse(node).style.windowType }.getOrNull()
        }
    }
    val onSelectWindowType: ((Int) -> Unit)? = if (session != null && !session.closed) {
        { type ->
            val node = session.value.node
            if (node != null && !session.closed) {
                runCatching {
                    val spec = DialogCapabilities.parse(node)
                    val updated = spec.copy(style = spec.style.copy(windowType = type))
                    session.update(
                        session.value.copy(
                            node = node.copy(
                                configuration = node.configuration + DialogCapabilities.config(updated),
                                boundParameters = node.boundParameters - "spec",
                            ),
                        ),
                    )
                }
                back()
            }
        }
    } else {
        null
    }
    if (!restored || loadError.isNotEmpty()) {
        PageList("窗口优先级选择", back) {
            item { if (loadError.isEmpty()) LoadingPlaceholder() else HintText(loadError, true) }
        }
    } else WindowReferenceContent(state, back, session == null || session.closed, selectedType, onSelectWindowType)
}

@Composable internal fun WindowReferenceContent(
    state: RuntimeWindowState?,
    back: () -> Unit,
    ended: Boolean = false,
    selectedType: Int? = null,
    onSelect: ((Int) -> Unit)? = null,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val rows = remember(state?.levels, query) { filterWindowReference(state?.levels.orEmpty(), query) }
    HukoriPage("窗口优先级选择", back, fixedTitle = true, bottom = {
        AppSearchBar(query, { query = it }, expanded, { expanded = it }, "搜索名称、编号或用途", {}, { query = "" },
            modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
            inputModifier = Modifier.testTag("window_reference_search"),
            consumeBack = true)
    }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal)).imePadding()) {
            val side = if (com.hewei.hukori.ui.design.rememberIsWideScreen()) ((maxWidth - 800.dp) / 2).coerceAtLeast(12.dp) else 12.dp
            androidx.compose.foundation.lazy.LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = side, end = side, top = 8.dp, bottom = com.hewei.hukori.ui.design.pageBottomInset + 36.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state != null && !ended) item {
                    HintText("${state.host} / 显示屏 ${state.displayId}（点击可用项直接选用）\n\n${state.stackingNote}")
                }
                if (ended || state == null || state.levels.isEmpty()) item {
                    HintText(if (ended) "编辑会话已结束。" else state?.error?.takeIf(String::isNotBlank)
                        ?: "system_server 窗口宿主尚未就绪，需要加载新版系统模块。")
                } else if (rows.isEmpty()) item { HintText("没有匹配的窗口类型") }
                else items(rows, key = { it.type }) { level ->
                    val chosen = selectedType == level.type
                    val clickable = level.available && onSelect != null
                    Card(Modifier.testTag("window_reference_${level.type}")) {
                        BasicComponent(
                            title = level.name,
                            summary = buildString {
                                append(windowTypeUsageHint(level.type))
                                append("\n编号 ${level.type} / 策略层级 ${level.layer} / ")
                                append(if (level.available) "可选" else "不可用")
                                if (level.reason.isNotBlank()) append("\n${level.reason}")
                            },
                            enabled = level.available || chosen,
                            onClick = if (clickable) { { onSelect(level.type) } } else null,
                            endActions = if (onSelect != null) {
                                { RadioButton(selected = chosen, onClick = null) }
                            } else {
                                {}
                            },
                        )
                    }
                }
            }
        }
    }
}

private fun windowTypeUsageHint(type: Int): String = when (type) {
    2002 -> "低层系统窗口：位于大多数应用上方，但在常规系统弹窗之下。"
    2008 -> "普通系统对话框：适合大多数日常确认与表单交互，通常不遮挡输入法。"
    2007 -> "优先电话窗口：适合来电或紧急提醒，层级高于普通应用。"
    2038 -> "标准应用悬浮层：Android 8+ 通用悬浮窗层级，兼容性最好。"
    2003 -> "系统警告窗口：传统高层提示窗口，高于普通悬浮窗。"
    2009 -> "锁屏对话框：可在锁屏界面上方直接显示并交互。"
    2020 -> "音量面板层：与系统音量条同级，适合快捷控制面板。"
    2010 -> "系统错误窗口：极高层级，可能覆盖状态栏与输入法，不建议用于输入对话框。"
    2035 -> "无障碍悬浮窗：适合无障碍辅助提示与覆盖层。"
    else -> "系统窗口类型 $type，按策略层级决定前后遮挡顺序。"
}

internal fun filterWindowReference(rows: List<DialogWindowLevel>, query: String): List<DialogWindowLevel> {
    val term = query.trim()
    return rows.filter { term.isEmpty() || it.name.contains(term, true) || it.type.toString().contains(term) ||
        it.reason.contains(term, true) || windowTypeUsageHint(it.type).contains(term, true) }.sortedWith(compareByDescending<DialogWindowLevel> { it.layer }.thenBy { it.type })
}
