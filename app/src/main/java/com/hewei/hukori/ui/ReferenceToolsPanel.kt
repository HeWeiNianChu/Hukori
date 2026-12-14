package com.hewei.hukori.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriPanelSwap
import com.hewei.hukori.ui.design.HukoriFormSwap
import com.hewei.hukori.ui.design.LocalHukoriContentActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal data class ReferenceCandidate(val name: String, val type: String, val token: String, val description: String = "")
internal data class ReferenceCandidateState(
    val rows: List<ReferenceCandidate> = emptyList(), val loading: Boolean = false, val error: String = "",
) {
    val phase: String get() = when { rows.isNotEmpty() -> "rows"; loading -> "loading"; error.isNotEmpty() -> "error"; else -> "empty" }
}

private fun variableValuePreview(value: VariableValue): String = when {
    value.secret -> "••••••"
    !value.isSet -> "未赋值"
    value.type == VariableType.DICTIONARY -> {
        val count = value.dictionary?.entries?.size
        if (count != null) "字典（$count 个键）" else "字典（已设置）"
    }
    value.type == VariableType.OBJECT -> "对象实例"
    value.items != null -> value.items.orEmpty().take(4).joinToString(", ") { it.take(16) }.take(60)
    else -> value.scalar.take(60).replace('\n', ' ').trim()
}

/** Request ownership lives outside animated content; outgoing pages never start reads. */
@Composable private fun referenceCandidates(editor: ReferenceEditorScope?, category: String,
    catalog: InputVariableCatalog?, retry: Int, active: Boolean): ReferenceCandidateState {
    val generation = editor?.vm?.repo?.generation?.collectAsState()?.value ?: 0L
    val owner = if (category == "parameters") editor?.rule?.id.orEmpty() else ""
    val seeds = if (category == "parameters" && editor != null)
        editor.rule.parameters.mapValues { VariableValue(it.value) } + editor.rule.commandParameters else emptyMap()
    val locals = remember(editor?.rule?.locals, category) {
        if (category == "locals" && editor != null) editor.rule.locals.map { (name, value) ->
            ReferenceCandidate(name, VariableKind.of(value).label, "localVarOf$$name", variableValuePreview(value))
        }.sortedBy { it.name } else emptyList()
    }
    val contexts = remember(editor?.rule, editor?.nodeId, editor?.kind, category) {
        if (category == "context" && editor != null) referenceContext(editor).map {
            ReferenceCandidate(it.key, it.type, it.expression, it.description.lines().firstOrNull(String::isNotBlank)?.trim().orEmpty())
        }.sortedBy { it.name }
        else emptyList()
    }
    fun rows(values: Map<String, VariableValue>) = values.map { (name, value) ->
        ReferenceCandidate(name, VariableKind.of(value).label, (if (category == "globals") "globalVarOf$" else "argOf$") + name, variableValuePreview(value))
    }.sortedBy { it.name }
    val local = category in setOf("context", "locals") || (category == "parameters" && editor?.persisted == false)
    var state by remember(editor?.rule?.id, category, generation, seeds, locals, contexts, catalog) { mutableStateOf(when {
        category == "tools" -> ReferenceCandidateState()
        category == "context" -> ReferenceCandidateState(contexts)
        category == "locals" -> ReferenceCandidateState(locals)
        local -> ReferenceCandidateState(rows(seeds))
        else -> ReferenceCandidateState(rows(catalog?.cached(owner, generation).orEmpty() + seeds), loading = true)
    }) }
    LaunchedEffect(editor?.rule?.id, category, generation, seeds, catalog, retry, active) {
        if (!active || local || category == "tools" || catalog == null) return@LaunchedEffect
        state = state.copy(loading = true, error = "")
        try { state = ReferenceCandidateState(rows(catalog.load(owner, generation) + seeds)) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { state = state.copy(loading = false, error = failure.message ?: "无法读取变量") }
    }
    return state
}

private data class ReferencePanelSnapshot(val category: String, val candidates: ReferenceCandidateState)

@Composable internal fun ReferenceToolsContent(
    editor: ReferenceEditorScope?, category: String, active: Boolean,
    select: (String) -> Unit, dismiss: () -> Unit,
    canUndo: Boolean, canRedo: Boolean, undo: () -> Unit, redo: () -> Unit,
    paste: () -> Unit, insert: (String) -> Unit,
    catalog: InputVariableCatalog? = editor?.vm?.inputVariables,
    previewText: String? = null,
    continuousInsert: Boolean = false,
    onContinuousInsertChange: ((Boolean) -> Unit)? = null,
) {
    var retry by remember { mutableIntStateOf(0) }
    var queries by rememberSaveable(stateSaver=mapSaver<Map<String, String>>(
        save={it}, restore={saved -> saved.mapValues { it.value as String }},
    )) { mutableStateOf(emptyMap<String, String>()) }
    var expanded by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun navigate(next: String) { focus.clearFocus(); keyboard?.hide(); expanded=false; select(next) }
    TransientBackHandler(active && category != "tools") { navigate("tools") }
    val candidates = referenceCandidates(editor, category, catalog, retry, active)
    val target = ReferencePanelSnapshot(category, candidates)
    HukoriPanelSwap(target, backwards=category == "tools", modifier=Modifier.fillMaxWidth().testTag("reference_panel_content"),
        contentKey={it.category}) { shown ->
        var alive by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { alive = false } }
        val current by rememberUpdatedState(active && LocalHukoriContentActive.current &&
            shown.category == category)
        fun acceptsInput() = alive && current
        val heading: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (shown.category != "tools") IconButton(onClick = { if (acceptsInput()) navigate("tools") },
                        modifier = Modifier.size(48.dp).testTag("reference_tools_back")) {
                        Icon(controlIcon("material:ArrowBack"), "返回输入工具")
                    }
                    Text(when (shown.category) {
                        "globals" -> "全局变量"
                        "parameters" -> "指令参数"
                        "locals" -> "局部变量"
                        "context" -> "上下文变量"
                        else -> "输入工具"
                    }, Modifier.weight(1f), style = MiuixTheme.textStyles.title4)
                    if (onContinuousInsertChange != null) {
                        Box(
                            Modifier
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(if (continuousInsert) MiuixTheme.colorScheme.primaryContainer else MiuixTheme.colorScheme.surfaceContainerHigh)
                                .clickable { if (acceptsInput()) onContinuousInsertChange(!continuousInsert) }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                                .testTag("reference_continuous_toggle"),
                        ) {
                            Text(
                                text = if (continuousInsert) "连续插入" else "单次插入",
                                style = MiuixTheme.textStyles.footnote2,
                                color = if (continuousInsert) MiuixTheme.colorScheme.onPrimaryContainer else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        Spacer(Modifier.width(4.dp))
                    }
                    IconButton(onClick = { if (acceptsInput()) dismiss() },
                        modifier = Modifier.size(48.dp).testTag("reference_tools_close")) {
                        Icon(controlIcon("material:Close"), "完成并关闭输入工具")
                    }
                }
                if (previewText != null) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                            .testTag("reference_live_preview"),
                    ) {
                        Text(
                            text = previewText.ifEmpty { "（当前内容为空）" },
                            style = MiuixTheme.textStyles.footnote1,
                            color = if (previewText.isEmpty()) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.onSurface,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (shown.category == "tools") Column(Modifier.fillMaxWidth()) {
            heading()
            ReferenceToolsGrid(editor != null, canUndo, canRedo,
                undo = { if (acceptsInput()) undo() }, redo = { if (acceptsInput()) redo() },
                paste = { if (acceptsInput()) paste() }, select = { if (acceptsInput()) navigate(it) })
        } else {
            val query = queries[shown.category].orEmpty()
            ReferenceCandidateLayout(heading = {
                Column {
                    heading()
                    AppSearchBar(query, { if (acceptsInput()) queries = queries + (shown.category to it) }, expanded,
                        { if (acceptsInput()) expanded = it }, "搜索名称或说明", {},
                        { if (acceptsInput()) queries = queries - shown.category },
                        inputModifier = Modifier.testTag("reference_candidate_search"))
                    Spacer(Modifier.height(8.dp))
                }
            }) {
                ReferenceCandidateList(shown.category, shown.candidates, query,
                    retry = { if (acceptsInput()) retry++ }, insert = { if (acceptsInput()) insert(it) })
            }
        }
    }

}

@Composable private fun ReferenceToolsGrid(variablesEnabled: Boolean, canUndo: Boolean, canRedo: Boolean,
    undo: () -> Unit, redo: () -> Unit, paste: () -> Unit, select: (String) -> Unit) {
    data class Tool(val title: String, val icon: String, val tag: String, val enabled: Boolean, val click: () -> Unit)
    val tools = listOf(
        Tool("撤销", "Undo", "input_history_back", canUndo, undo),
        Tool("重做", "Redo", "input_history_forward", canRedo, redo),
        Tool("粘贴", "ContentPaste", "input_paste", true, paste),
        Tool("全局变量", "Storage", "input_globals", variablesEnabled) {select("globals")},
        Tool("指令参数", "Tune", "input_parameters", variablesEnabled) {select("parameters")},
        Tool("局部变量", "Label", "input_locals", variablesEnabled) {select("locals")},
        Tool("上下文变量", "DataObject", "input_context", variablesEnabled) {select("context")},
    )
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = (maxWidth.value / (88f * LocalDensity.current.fontScale)).toInt().coerceIn(1,3)
        Column(Modifier.verticalScroll(rememberScrollState()).testTag("reference_tools_grid"), verticalArrangement=Arrangement.spacedBy(8.dp)) {
            tools.chunked(columns).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    row.forEach { tool ->
                        IconButton(onClick=tool.click, enabled=tool.enabled, cornerRadius=16.dp,
                            backgroundColor=MiuixTheme.colorScheme.secondaryVariant,
                            modifier=Modifier.weight(1f).heightIn(min=72.dp).testTag(tool.tag)
                                .semantics { role=Role.Button; if(!tool.enabled) disabled() }) {
                            val tint=if(tool.enabled)MiuixTheme.colorScheme.onSecondaryVariant else MiuixTheme.colorScheme.disabledOnSecondaryVariant
                            Column(Modifier.padding(horizontal=4.dp,vertical=12.dp), horizontalAlignment=Alignment.CenterHorizontally,
                                verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                Icon(controlIcon("material:${tool.icon}"), null, Modifier.size(24.dp), tint=tint)
                                Text(tool.title, style=MiuixTheme.textStyles.footnote1, color=tint, textAlign=TextAlign.Center)
                            }
                        }
                    }
                    repeat(columns-row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** The dialog has already consumed IME and system insets. Reserve chrome before the stable viewport. */
@Composable private fun ReferenceCandidateLayout(heading: @Composable () -> Unit, content: @Composable () -> Unit) {
    FormCandidateLayout(heading=heading,content=content)
}

private data class ReferenceListSnapshot(val state: ReferenceCandidateState, val filtered: List<ReferenceCandidate>)

@Composable private fun ReferenceCandidateList(category: String, state: ReferenceCandidateState, query: String,
    retry: () -> Unit, insert: (String) -> Unit) {
    val filtered = remember(state.rows, query) {
        val q = query.trim()
        if (q.isEmpty()) state.rows
        else state.rows.filter {
            it.name.contains(q, true) || it.description.contains(q, true) || it.type.contains(q, true)
        }
    }
    var showSpinner by remember { mutableStateOf(false) }
    LaunchedEffect(state.loading, state.rows.isEmpty()) {
        showSpinner = false
        if (state.loading && state.rows.isEmpty()) { delay(150); showSpinner = true }
    }
    HukoriFormSwap(ReferenceListSnapshot(state, filtered), Modifier.fillMaxSize().testTag("reference_candidate_area"),
        contentKey = { it.state.phase }, animateHeight = false) { shown ->
        var alive by remember { mutableStateOf(true) }
        DisposableEffect(Unit) { onDispose { alive = false } }
        val current by rememberUpdatedState(LocalHukoriContentActive.current)
        fun acceptsInput() = alive && current
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when {
                shown.state.rows.isNotEmpty() -> Column(Modifier.fillMaxSize()) {
                    if (shown.state.error.isNotEmpty()) ReferenceReadError(shown.state.error, true) { if (acceptsInput()) retry() }
                    if (shown.filtered.isEmpty()) Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        Text("没有匹配项", color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    } else LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                        items(shown.filtered, key = { it.name }) { row ->
                            val subtitle = listOf(row.type, row.description).filter(String::isNotBlank).joinToString(" / ")
                            BasicComponent(title = row.name, summary = subtitle, onClick = { if (acceptsInput()) insert(row.token) },
                                modifier = Modifier.testTag("reference_candidate_${row.name}").formPreferenceInteraction())
                        }
                    }
                }
                shown.state.loading -> if (showSpinner) InfiniteProgressIndicator(modifier = Modifier.testTag("reference_loading_spinner"))
                shown.state.error.isNotEmpty() -> ReferenceReadError(shown.state.error, true) { if (acceptsInput()) retry() }
                else -> {
                    val emptyGuidance = when (category) {
                        "globals" -> "暂无全局变量，可在「管理 / 全局变量」中新建。"
                        "parameters" -> "当前指令暂无参数，可在「外观与进阶选项 / 指令参数」中添加。"
                        "locals" -> "当前指令暂无局部变量，可在「外观与进阶选项 / 局部变量」中添加。"
                        "context" -> "上游触发器或前序步骤暂无上下文输出。"
                        else -> "暂无可用条目"
                    }
                    Text(emptyGuidance, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 16.dp))
                }
            }
        }
    }
}

@Composable private fun ReferenceReadError(message: String, enabled: Boolean, retry: () -> Unit) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment=Alignment.CenterHorizontally) {
        HintText(message,error=true)
        TextButton("重试", retry, enabled=enabled, modifier=Modifier.testTag("reference_retry"))
    }
}
