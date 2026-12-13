package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.AppSymbols
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriDropdownPreference
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.TopBarIconButton
import com.hewei.hukori.ui.design.rememberHukoriDisclosureState

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hewei.hukori.ui.editor.ResultViewerState
import com.hewei.hukori.ui.editor.ResultTextViewer
import com.hewei.hukori.data.Repository
import com.hewei.hukori.data.StoreConnectionState
import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable internal fun ExecutionResultPage(repo: Repository, route: Route.ExecutionResult, back: () -> Unit, locate: (StepRecord) -> Unit = {}) {
    val requests by repo.executions.submissions.collectAsStateWithLifecycle()
    val records by repo.executions.records.collectAsStateWithLifecycle()
    val running by repo.executions.running.collectAsStateWithLifecycle()
    val connection by repo.connection.collectAsStateWithLifecycle()
    var activeRequestId by rememberSaveable(route.requestId, route.executionId) { mutableStateOf(route.requestId) }
    var activeExecutionId by rememberSaveable(route.requestId, route.executionId) { mutableStateOf(route.executionId) }
    val request = requests[activeRequestId] ?: requests.values.lastOrNull { activeExecutionId.isNotBlank() && it.executionId == activeExecutionId }
    val id = activeExecutionId.ifBlank { request?.executionId.orEmpty() }
    val record = records.firstOrNull { it.id == id }
    val ruleId = record?.ruleId ?: request?.ruleId.orEmpty()
    var loadedRule by remember(ruleId) { mutableStateOf<RuleDefinition?>(null) }
    LaunchedEffect(ruleId) {
        if (ruleId.isBlank()) { loadedRule = null; return@LaunchedEffect }
        loadedRule = withContext(Dispatchers.IO) { runCatching { repo.getRule(ruleId) }.getOrNull() }
    }
    var detail by remember(id) { mutableStateOf(repo.executions.cachedDetail(id)) }
    var loading by remember(id) { mutableStateOf(false) }
    var failure by remember(id) { mutableStateOf("") }
    var retry by remember(id) { mutableIntStateOf(0) }
    // 0 = all steps; 1..visibleSteps.size = specific step index + 1
    var stepSelection by rememberSaveable(id) { mutableIntStateOf(0) }
    var showTechnicalDetails by rememberSaveable(id) { mutableStateOf(false) }
    val technicalDisclosure = rememberHukoriDisclosureState(showTechnicalDetails, HukoriDisclosureScene.FormSection)
    val viewer: ResultViewerState = viewModel(key = "result-viewer:${route.requestId}:${route.executionId}:${route.actionsOnly}")
    val context = LocalContext.current
    DisposableEffect(repo) { val observer = repo.executions.observe(); onDispose { observer.close() } }
    LaunchedEffect(id, record?.status, connection, retry) {
        if (id.isBlank() || record == null || record.status == RunStatus.RUNNING) return@LaunchedEffect
        loading = true; failure = ""
        try { detail = repo.executions.detail(id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { failure = error.message ?: "详情读取失败" }
        finally { loading = false }
    }
    val visibleSteps = record?.steps.orEmpty().filter { !route.actionsOnly || !it.condition }
    val hiddenIds = if (route.actionsOnly) record?.steps.orEmpty().filter { it.condition }.map { it.nodeId }.toSet() else emptySet()
    val selectedStep = if (stepSelection > 0) visibleSteps.getOrNull(stepSelection - 1) else null
    val allSections = remember(detail, record, route.actionsOnly) {
        detail?.sections?.filter { it.nodeId !in hiddenIds } ?: buildList {
            record?.logs?.forEach { add(ResultSection("日志", it, kind = "log")) }
            visibleSteps.forEach { step ->
                step.output.filterKeys { it != "shellTruncated" }.forEach { (key, value) -> add(ResultSection(key, value, step.nodeId)) }
                step.error?.let { add(ResultSection("错误", it, step.nodeId, "error")) }
            }
            record?.error?.let { if (none { section -> section.kind == "error" && section.text == it }) add(ResultSection("错误", it, kind = "error")) }
        }
    }
    val sections = remember(allSections, selectedStep) {
        if (selectedStep == null) allSections
        else allSections.filter { it.nodeId == selectedStep.nodeId || (it.nodeId.isEmpty() && it.kind == "error") }
    }
    val document = remember(sections) { ResultDocument(sections) }
    val errorBlocks = remember(document) { document.blocks.filter { it.kind == "error" } }
    LaunchedEffect(document.text, stepSelection, id) {
        if (document.text.isNotEmpty() || (!loading && detail != null) || selectedStep != null) {
            viewer.accept(document.text, complete = detail != null, force = selectedStep != null || viewer.text != document.text && !viewer.selecting)
        }
    }
    val stepNames = remember(loadedRule, visibleSteps) {
        val allNodes = loadedRule?.let { it.conditions + it.actions }.orEmpty()
        visibleSteps.mapIndexed { index, item ->
            val node = if (allNodes.isNotEmpty()) NodeTree.find(allNodes, item.nodeId) else null
            val title = resolveStepDisplayName(item, node)
            "${index + 1}. $title / ${item.status.displayName()}"
        }
    }
    fun copy(value: String) {
        val copied = runCatching {
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("运行结果", value))
        }
        repo.executions.notice.value = if (copied.isSuccess) "已复制" else "复制失败，请选择较短的文本后重试"
    }
    fun rerun() {
        val targetRule = loadedRule
        if (ruleId.isBlank() && targetRule == null) {
            repo.executions.notice.value = "无法找到原指令，无法重新运行"
            return
        }
        val nextReqId = repo.executions.submitEditor(ruleId.ifBlank { targetRule!!.id }) {
            val fresh = withContext(Dispatchers.IO) { runCatching { repo.getRule(ruleId) }.getOrNull() } ?: requireNotNull(targetRule) { "指令不存在" }
            if (route.actionsOnly) fresh.actionSnapshot() else fresh.copy(hook = null)
        }
        activeRequestId = nextReqId
        activeExecutionId = ""
        stepSelection = 0
        detail = null
        failure = ""
    }
    val isRunning = record?.status == RunStatus.RUNNING || (request != null && request.executionId == null && request.error == null)
    val effectiveStatus = when {
        request?.error != null -> RunStatus.FAILED
        isRunning -> RunStatus.RUNNING
        else -> record?.status
    }
    val statusColor = when (effectiveStatus) {
        RunStatus.FAILED, RunStatus.TIMED_OUT -> MiuixTheme.colorScheme.error
        RunStatus.SUCCESS, RunStatus.RUNNING -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    val statusLabel = when {
        request?.error != null -> "提交失败"
        effectiveStatus != null -> effectiveStatus.displayName()
        else -> "等待中"
    }
    val totalDurationNs = request?.resultVisibleDurationNs
        ?: record?.runtimeDurationNs
        ?: visibleSteps.mapNotNull { it.executionDurationNs }.takeIf { it.isNotEmpty() }?.sum()
    val displayTitle = record?.ruleName?.ifBlank { null } ?: loadedRule?.name?.ifBlank { null } ?: "运行结果"
    val canRerun = !isRunning && connection == StoreConnectionState.CONNECTED && (ruleId.isNotBlank() || loadedRule != null)
    val active = LocalEntryActive.current
    val platformView = LocalView.current
    val complete = !loading && failure.isEmpty() && (detail != null || request?.error != null ||
        (record != null && record.status != RunStatus.RUNNING && !record.detailAvailable))
    val onDrawn: ((Long) -> Unit)? = if (active && complete && request != null && activeRequestId == request.requestId && request.resultVisibleDurationNs == null && viewer.text == document.text) {
        { at -> repo.executions.resultDrawn(request.requestId, at) }
    } else null

    HukoriPage(title = displayTitle, back = back, fixedTitle = true, actions = {
        TopBarIconButton(
            onClick = { copy(viewer.text) },
            icon = AppSymbols.Copy,
            contentDescription = "全部复制",
            enabled = viewer.text.isNotEmpty(),
            modifier = Modifier.testTag("execution_result_copy"),
        )
        TopBarIconButton(
            onClick = { viewer.requestSelectAll() },
            icon = AppSymbols.SelectAll,
            contentDescription = "全选文本",
            enabled = viewer.text.isNotEmpty(),
            modifier = Modifier.testTag("execution_result_selection"),
        )
        if (isRunning) {
            TopBarIconButton(
                onClick = { (record?.ruleId ?: request?.ruleId)?.let { repo.executions.cancelRule(it) } },
                icon = AppSymbols.Close,
                contentDescription = "取消运行",
            )
        } else if (canRerun) {
            TopBarIconButton(
                onClick = ::rerun,
                icon = AppSymbols.Play,
                contentDescription = "重新运行",
                modifier = Modifier.testTag("execution_result_rerun"),
            )
        }
    }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).navigationBarsPadding()
            .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))) {
            val headerMaxHeight = maxHeight * .55f
            Column(Modifier.fillMaxSize()) {
                FormBlocks(Modifier.fillMaxWidth().heightIn(max = headerMaxHeight)
                    .verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp)) {
                    // Hero summary card: status badge, total duration, and primary re-run button
                    Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(14.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .squircleSurface(statusColor.copy(alpha = 0.14f), 10.dp)
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Text(
                                    text = statusLabel,
                                    style = MiuixTheme.textStyles.body2,
                                    fontWeight = FontWeight.SemiBold,
                                    color = statusColor,
                                )
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = "总耗时 ${formatExecutionDuration(totalDurationNs)}",
                                    style = MiuixTheme.textStyles.body1,
                                    fontWeight = FontWeight.Medium,
                                )
                                val subtitle = buildList {
                                    if (visibleSteps.isNotEmpty()) add("${visibleSteps.size} 个步骤")
                                    selectedStep?.executionDurationNs?.let { add("当前步 ${formatExecutionDuration(it)}") }
                                }.joinToString(" / ")
                                if (subtitle.isNotEmpty()) MetaText(subtitle)
                            }
                            if (canRerun) {
                                TextButton(
                                    text = "重新运行",
                                    onClick = ::rerun,
                                    colors = ButtonDefaults.textButtonColorsPrimary(),
                                )
                            } else if (isRunning) {
                                InfiniteProgressIndicator(size = 20.dp, color = statusColor)
                            }
                        }
                    }

                    // Error highlight card
                    val primaryError = request?.error ?: errorBlocks.firstOrNull()?.text
                    if (!primaryError.isNullOrBlank()) {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.errorContainer),
                            insideMargin = PaddingValues(14.dp),
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Icon(AppSymbols.Info, null, Modifier.size(18.dp), tint = MiuixTheme.colorScheme.error)
                                    Text("错误详情", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.SemiBold, color = MiuixTheme.colorScheme.onErrorContainer)
                                }
                                SelectionContainer {
                                    Text(
                                        text = if (errorBlocks.size > 1) errorBlocks.joinToString("\n") { it.text } else primaryError,
                                        style = MiuixTheme.textStyles.footnote1,
                                        color = MiuixTheme.colorScheme.onErrorContainer,
                                    )
                                }
                            }
                        }
                    }

                    // Step selector with real step names and per-step status
                    if (visibleSteps.size > 1) {
                        val stepItems = listOf("全部步骤（${visibleSteps.size}）") + stepNames
                        PreferenceSurface {
                            HukoriDropdownPreference(
                                title = "执行步骤",
                                items = stepItems,
                                selectedIndex = stepSelection.coerceIn(stepItems.indices),
                                onSelectedIndexChange = { nextIndex ->
                                    stepSelection = nextIndex
                                    if (nextIndex == 0) viewer.requestScrollToLine(0)
                                    else {
                                        val chosen = visibleSteps.getOrNull(nextIndex - 1)
                                        chosen?.nodeId?.let { nodeId -> document.startLineForNode(nodeId)?.let(viewer::requestScrollToLine) }
                                    }
                                },
                            )
                        }
                    }

                    val activeStep = selectedStep ?: visibleSteps.firstOrNull { it.diagnostic != null } ?: visibleSteps.firstOrNull()
                    activeStep?.takeIf { it.diagnostic != null }?.let { problem ->
                        TextButton("定位到出错代码行", { locate(problem) }, modifier = Modifier.padding(horizontal = 4.dp))
                    }

                    // Section heading jump chips from ResultDocument
                    if (document.blocks.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            document.blocks.forEach { block ->
                                val isErrorBlock = block.kind == "error"
                                val chipBg = if (isErrorBlock) MiuixTheme.colorScheme.errorContainer else MiuixTheme.colorScheme.surfaceContainer
                                val chipFg = if (isErrorBlock) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurface
                                val prefix = when (block.kind) {
                                    "log" -> "日志"
                                    "error" -> "错误"
                                    else -> "输出 / ${block.label}"
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(chipBg)
                                        .clickable { viewer.requestScrollToLine(block.startLine) }
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        text = "$prefix (L${block.startLine + 1})",
                                        style = MiuixTheme.textStyles.footnote1,
                                        fontWeight = if (isErrorBlock) FontWeight.SemiBold else FontWeight.Medium,
                                        color = chipFg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }

                    // Collapsible technical runtime identity (android / UID 1000, branch path)
                    val process = activeStep?.actualProcess?.ifBlank { null } ?: record?.actualProcess?.ifBlank { null }
                    val uid = if (activeStep != null && (activeStep.actualProcess.isNotBlank() || activeStep.language == Language.SHELL)) activeStep.actualUid else record?.uid ?: -1
                    DisclosureHeading(
                        title = "运行详情",
                        state = technicalDisclosure,
                        onToggle = { showTechnicalDetails = !showTechnicalDetails },
                    )
                    HukoriReveal(technicalDisclosure) {
                        FormPreferences {
                            BasicComponent(
                                title = "运行进程 / UID",
                                summary = "${process ?: "等待执行端"} / UID ${if (uid >= 0) uid.toString() else "未知"}",
                            )
                            activeStep?.executionDurationNs?.let { stepNs ->
                                BasicComponent(title = "当前步骤耗时", summary = formatExecutionDuration(stepNs))
                            }
                            record?.queueDurationNs?.let { queueNs ->
                                BasicComponent(title = "队列等待耗时", summary = formatExecutionDuration(queueNs))
                            }
                            activeStep?.branchPath?.takeIf { it.isNotEmpty() }?.let { path ->
                                BasicComponent(title = "分支路径", summary = path.joinToString(" › "))
                            }
                        }
                    }

                    if (connection != StoreConnectionState.CONNECTED || record?.ruleId?.let { running[it]?.unknown } == true)
                        MetaText("连接已断开，执行状态待确认", modifier = Modifier.padding(horizontal = 16.dp))
                    Box(Modifier.fillMaxWidth().height(4.dp).padding(horizontal = 12.dp)) {
                        if (loading) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (failure.isNotEmpty()) Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        MetaText(failure, true, Modifier.weight(1f)); TextButton("重试", { retry++ })
                    }
                    if (detail?.truncated == true) MetaText("结果达到采集上限，复制内容为已保留部分", modifier = Modifier.padding(horizontal = 16.dp))
                    else if (record != null && record.status != RunStatus.RUNNING && !loading && detail == null)
                        MetaText("此记录仅保留摘要；完整详情不可用", modifier = Modifier.padding(horizontal = 16.dp))
                }
                if (viewer.text.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth().drawWithContent {
                    drawContent()
                    onDrawn?.let { observer ->
                        val at = android.os.SystemClock.elapsedRealtimeNanos()
                        platformView.post { observer(at) }
                    }
                }, contentAlignment = Alignment.Center) {
                    Text(
                        if (isRunning || loading) "等待结果…" else if (request?.error != null) "可点击上方重新运行或返回修改" else if (selectedStep != null) "此步骤无文本输出" else "暂无文本输出",
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                } else ResultTextViewer(viewer, Modifier.weight(1f).fillMaxWidth().testTag("execution_result_text"), onDrawn)
            }
        }
    }
}

private fun resolveStepDisplayName(step: StepRecord, node: ScriptNode?): String {
    if (step.componentId.isNotBlank()) {
        BuiltinCapabilities.find(step.componentId, step.componentVersion.coerceAtLeast(1))?.name?.takeIf { it.isNotBlank() }?.let { return it }
    }
    node?.component?.let { ref ->
        BuiltinCapabilities.find(ref.id, ref.version)?.name?.takeIf { it.isNotBlank() }?.let { return it }
    }
    node?.provider?.takeIf { it.isNotBlank() }?.let { provider ->
        BuiltinCapabilities.definitions.firstOrNull { it.script?.provider == provider }?.name?.let { return it }
    }
    node?.note?.takeIf { it.isNotBlank() }?.let { return it.lines().first().take(20) }
    val prefix = if (step.condition) "条件" else "动作"
    return "$prefix / ${step.language.displayName()}"
}
