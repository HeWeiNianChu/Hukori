package com.hewei.hukori.ui

import androidx.compose.animation.*
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.launch
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.ui.icons.IconRegistry
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Stable internal class RuleDraft(val session: com.hewei.hukori.data.CommandEditSession,
    private val observed: State<RuleDefinition>, private val acceptsInput: () -> Boolean = { true }) {
    val key get() = session.key
    val rule get() = observed.value
    fun update(next: RuleDefinition) { if (acceptsInput() && !session.closed) session.update(next) }
}
@Composable internal fun rememberDraft(vm: HukoriViewModel, key: String, initial: ()->RuleDefinition): RuleDraft {
    // The leaving entry remains composed until its animation ends, even after session closure.
    val session = remember(vm.repo,key) { requireNotNull(vm.repo.edits.find(key)) { "编辑会话尚未载入" } }
    // All editor pages observe the same working copy, including updates made on child pages.
    val value = session.working.collectAsState()
    return remember(session) { RuleDraft(session, value) }
}
@Composable internal fun CommandEditor(vm: HukoriViewModel,route: Route.Editor,back: ()->Unit,open: (Route)->Unit) {
    var ready by remember(route.id) { mutableStateOf(false) }
    var failure by remember(route.id) { mutableStateOf("") }
    LaunchedEffect(route.id) {
        try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val key=route.id.ifBlank { if(route.command) "new-command" else "new-rule" }
                if (vm.repo.edits.find(key) == null) {
                    val initial = if (route.id.isNotBlank()) vm.repo.getRule(route.id) else newCommandDefinition(route.command)
                    vm.repo.edits.open(key, initial, route.id.isNotBlank())
                }
            };ready=true
        } catch(e:Exception){failure=e.message.orEmpty()}
    }
    val connection by vm.repo.connection.collectAsState()
    if(!ready) {
        PageList("编辑指令",back) { item { if(failure.isNotEmpty())HintText(failure,true) else if(connection!=com.hewei.hukori.data.StoreConnectionState.CONNECTED)HintText("系统存储只读，连接恢复后可以编辑") else LoadingPlaceholder() } }
    } else LoadedCommandEditor(vm,route,back,open)
}
@Composable private fun LoadedCommandEditor(vm: HukoriViewModel,route: Route.Editor,back: ()->Unit,open: (Route)->Unit) {
    val key = route.id.ifBlank { if(route.command) "new-command" else "new-rule" }
    val draft = rememberDraft(vm,key) { vm.repo.cachedRule(route.id) ?: RuleDefinition(name = "",actions = emptyList(),hook = null,triggers=emptyList(),automatic=!route.command) }
    val rule = draft.rule
    val editSession = draft.session
    val recovery by editSession.recovery.collectAsState()
    val checkpointError by editSession.error.collectAsState()
    val askLeave by editSession.confirmExit.collectAsState()
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    fun exit() { if(saving)return; if (editSession.modified) editSession.confirmExit.value = true else vm.work { editSession.discard(); kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { back() } } }
    var orderingKind by rememberSaveable(key) { mutableStateOf<CapabilityKind?>(null) }
    if (orderingKind == null) {
        LiveEditBackHandler(editSession.working, { editSession.modified }, busy = saving) { exit() }
    }
    val owner = LocalLifecycleOwner.current
    val lifecycle by owner.lifecycle.currentStateAsState()
    DisposableEffect(editSession, owner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) editSession.checkpointImmediately()
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); editSession.checkpointImmediately() }
    }
    var error by remember { mutableStateOf("") }
    val titleFocusRequester = remember { FocusRequester() }
    val focus=LocalFocusManager.current
    val keyboard=LocalSoftwareKeyboardController.current
    var descriptionFocused by remember {mutableStateOf(false)}
    var descriptionExpanded by rememberSaveable(key) { mutableStateOf(rule.description.isNotBlank()) }
    val descriptionMotion = com.hewei.hukori.ui.design.rememberHukoriDisclosureState(descriptionExpanded, HukoriDisclosureScene.CommandDescription)
    val transitionRunning = top.yukonga.miuix.kmp.nav.core.LocalNavTransitionScope.current.isRunning
    val animateNodeChanges = lifecycle == androidx.lifecycle.Lifecycle.State.RESUMED && !transitionRunning
    // The working copy is always current, including while a configuration page covers this one.
    var lastNodeIds by remember(key) { mutableStateOf(emptyList<String>()) }
    var movingNodes by remember(key) { mutableStateOf(false) }
    val nodeIds = rule.triggerInstances().map { it.id } + rule.conditions.map { it.id } + rule.actions.map { it.id }
    LaunchedEffect(nodeIds, animateNodeChanges) {
        movingNodes = animateNodeChanges && lastNodeIds.toSet() == nodeIds.toSet() && lastNodeIds != nodeIds
        lastNodeIds = nodeIds
        if (movingNodes) kotlinx.coroutines.delay(CommandMotionMillis.toLong())
        movingNodes = false
    }
    val triggerRows = rememberCommandNodeVisuals(rule, CapabilityKind.TRIGGER, animateNodeChanges)
    val conditionRows = rememberCommandNodeVisuals(rule, CapabilityKind.CONDITION, animateNodeChanges)
    val actionRows = rememberCommandNodeVisuals(rule, CapabilityKind.ACTION, animateNodeChanges)
    val listState = rememberLazyListState()
    val nodeOverscroll = rememberOverscrollEffect()
    val eventOverscroll = remember(nodeOverscroll) { nodeOverscroll?.withoutVisualEffect() }
    val running by vm.executions.running.collectAsState()
    val records by vm.executions.records.collectAsState()
    var lastRunSubmittedAt by remember(key) { mutableLongStateOf(0L) }
    var lastRunActionsOnly by remember(key) { mutableStateOf(true) }
    var dismissedRecordId by remember(key) { mutableStateOf("") }
    val isRunning = running[rule.id] != null
    val latestTestRecord = remember(records, rule.id, lastRunSubmittedAt, dismissedRecordId) {
        if (lastRunSubmittedAt <= 0L) null
        else records.firstOrNull {
            it.ruleId == rule.id && it.startedAt >= lastRunSubmittedAt - 2000L && it.status != RunStatus.RUNNING && it.id != dismissedRecordId
        }
    }
    fun startTestRun(snapshot: RuleDefinition, actionsOnly: Boolean) {
        dismissedRecordId = ""
        lastRunActionsOnly = actionsOnly
        lastRunSubmittedAt = System.currentTimeMillis()
        vm.executions.run(snapshot, actionsOnly = actionsOnly)
    }
    fun saveCommand() {
        if (saving) return
        if (draft.rule.name.isBlank()) {
            error = "请先填写指令标题后再保存"
            scope.launch {
                listState.animateScrollToItem(0)
                runCatching { titleFocusRequester.requestFocus() }
                keyboard?.show()
            }
            return
        }
        saving = true
        vm.work {
            try { editSession.commit(); kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { back() } }
            catch (failure: Exception) { error = failure.message ?: "保存失败，修改仍保留" }
            finally { saving = false }
        }
    }
    val activeOrdering = orderingKind
    if (activeOrdering != null) {
        androidx.activity.compose.BackHandler(enabled = true) { orderingKind = null }
        val initialRows = remember(activeOrdering, rule) {
            when (activeOrdering) {
                CapabilityKind.TRIGGER -> rule.triggerInstances().map { t ->
                    val f = NodeFragment(CapabilityKind.TRIGGER, trigger = t)
                    ManagedRow(t.id, nodeTitle(f, vm), f.configuredSummary(t.component?.let(vm.repo::cachedCapability)), t.enabled)
                }
                CapabilityKind.CONDITION -> rule.conditions.map { n ->
                    val f = NodeFragment(CapabilityKind.CONDITION, node = n)
                    ManagedRow(n.id, nodeTitle(f, vm), f.configuredSummary(n.component?.let(vm.repo::cachedCapability)), n.enabled, n.invert)
                }
                CapabilityKind.ACTION -> rule.actions.map { n ->
                    val f = NodeFragment(CapabilityKind.ACTION, node = n)
                    ManagedRow(n.id, nodeTitle(f, vm), f.configuredSummary(n.component?.let(vm.repo::cachedCapability)), n.enabled)
                }
            }
        }
        var pendingIds by remember(activeOrdering) { mutableStateOf(initialRows.map { it.id }) }
        val rowById = remember(initialRows) { initialRows.associateBy { it.id } }
        val orderRows = remember(pendingIds, rowById) {
            pendingIds.mapNotNull(rowById::get) + initialRows.filterNot { it.id in pendingIds }
        }
        CollectionListPage(
            title = "排序${activeOrdering.editorLabel()}",
            originalTitle = activeOrdering.editorLabel(),
            rows = orderRows,
            back = { orderingKind = null },
            save = {
                val ids = orderRows.map { it.id }
                draft.session.transform { current ->
                    when (activeOrdering) {
                        CapabilityKind.TRIGGER -> {
                            val byId = current.triggerInstances().associateBy { it.id }
                            current.copy(hook = null, automatic = true, triggers = ids.mapNotNull(byId::get))
                        }
                        CapabilityKind.CONDITION -> {
                            val byId = current.conditions.associateBy { it.id }
                            current.copy(conditions = ids.mapNotNull(byId::get))
                        }
                        CapabilityKind.ACTION -> {
                            val byId = current.actions.associateBy { it.id }
                            current.copy(actions = ids.mapNotNull(byId::get))
                        }
                    }
                }
                orderingKind = null
            },
            add = {},
            canAdd = false,
            edit = {},
            copy = {},
            delete = {},
            reorder = { ids -> pendingIds = ids },
            orderOnly = true,
            showRename = false,
        )
        return
    }
    HukoriPage(title = (if(route.id.isBlank())"新建" else "编辑")+(if(rule.isCommand)"一键指令" else "自动指令"),
            back = ::exit, fixedTitle = true, actions = {
                TopBarIconButton(
                    onClick = {
                        if (isRunning) {
                            vm.executions.cancelRule(rule.id)
                        } else {
                            startTestRun(rule.copy(name = rule.name.ifBlank { "未命名测试指令" }).actionSnapshot(), actionsOnly = true)
                        }
                    },
                    icon = if (isRunning) controlIcon("material:Stop") else AppSymbols.Play,
                    contentDescription = if (isRunning) "停止执行" else "执行动作",
                    enabled = isRunning || rule.actions.any { it.enabled },
                    modifier = Modifier.testTag("command_run"),
                )
                Box {
                    TopBarIconButton(
                        onClick = ::saveCommand,
                        icon = AppSymbols.Ok,
                        contentDescription = if (editSession.modified) "保存（有未保存修改）" else "保存",
                        modifier = Modifier.testTag("command_save"),
                        enabled = !saving,
                        loading = saving,
                    )
                    if (editSession.modified && !saving) {
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 6.dp, end = 6.dp)
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(MiuixTheme.colorScheme.error)
                                .testTag("command_save_dirty_dot"),
                        )
                    }
                }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().testTag("command_node_list").padding(padding).consumeWindowInsets(padding).imePadding()
            // Draw decorations and rows inside the same overscroll layer. The lazy list only
            // dispatches events, so Android's stretch cannot detach the rows from their surface.
            .then(if (nodeOverscroll != null) Modifier.overscroll(nodeOverscroll) else Modifier)
            .commandNodeSurfaces(listState, MiuixTheme.colorScheme.surfaceContainer, 12.dp),
            state=listState,overscrollEffect=eventOverscroll,contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 12.dp + com.hewei.hukori.ui.design.pageBottomInset),verticalArrangement = Arrangement.Top) {
            item(key="command_metadata") {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HukoriTextField(rule.name, { raw ->
                        val clean = raw.replace("\r", "").replace("\n", "")
                        draft.update(draft.rule.copy(name = clean))
                        if (clean.isNotBlank() && error == "请先填写指令标题后再保存") error = ""
                    },
                        Modifier.fillMaxWidth().focusRequester(titleFocusRequester).testTag("command_title"), label = "标题", singleLine = true,
                        trailingIcon = {
                            IconButton(onClick = {
                                if (descriptionExpanded && descriptionFocused) { focus.clearFocus(); keyboard?.hide() }
                                descriptionExpanded = !descriptionExpanded
                            }, modifier = Modifier.testTag("command_description_toggle")) {
                                // Use Miuix Symbol ExpandMore1 (true downward chevron) at 1.0x glyph scale.
                                Icon(AppSymbols.ExpandMore, if (descriptionExpanded) "收起描述" else "展开描述",
                                    Modifier.size(24.dp).testTag("command_description_glyph").graphicsLayer {
                                        rotationZ = 180f * descriptionMotion.progress
                                    })
                            }
                        })
                    CommandDescription(descriptionMotion) {
                        HukoriTextField(rule.description,{draft.update(draft.rule.copy(description=it))},
                            Modifier.fillMaxWidth().onFocusChanged {descriptionFocused=it.hasFocus}.testTag("command_description").semantics { contentDescription = "描述" }, label="描述",singleLine=false,maxLines=Int.MAX_VALUE)
                    }
                    if (!rule.isCommand) {
                        FormPreferences {
                            FormSwitchPreference(
                                title = "启用自动指令",
                                summary = if (rule.enabled) "保存后将按触发器自动响应" else "当前已停用，保存后不会自动触发",
                                checked = rule.enabled,
                                onCheckedChange = { draft.update(draft.rule.copy(enabled = it)) },
                            )
                        }
                    }
                }
            }
            if (checkpointError.isNotEmpty()) {
                item(key = "checkpoint_error") {
                    HintText("自动恢复副本写入异常：$checkpointError", true, Modifier.padding(horizontal = 4.dp, vertical = 4.dp))
                }
            }
            val enabledTriggerDeadlock = !rule.isCommand && rule.enabled && rule.triggerInstances().none { it.enabled }
            if (enabledTriggerDeadlock) {
                item(key = "trigger_deadlock_fix") {
                    Card(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "已启用的自动指令至少需要一个启用的触发器，否则无法保存。",
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.error,
                            )
                            Button(
                                onClick = {
                                    draft.update(draft.rule.copy(enabled = false))
                                    saveCommand()
                                },
                                modifier = Modifier.fillMaxWidth().testTag("command_disable_and_save"),
                            ) {
                                Text("停用并保存")
                            }
                        }
                    }
                }
            }
            if (latestTestRecord != null) {
                item(key = "test_run_banner") {
                    val statusLabel = when (latestTestRecord.status) {
                        RunStatus.SUCCESS -> if (!lastRunActionsOnly && latestTestRecord.steps.all { it.condition }) "条件通过（真）" else "测试执行成功"
                        RunStatus.NOT_MATCHED -> "条件未满足（假）"
                        RunStatus.CANCELLED -> "已停止执行"
                        RunStatus.TIMED_OUT -> "执行超时"
                        RunStatus.UNAVAILABLE -> "运行环境不可用"
                        else -> "执行失败"
                    }
                    val statusDetail = latestTestRecord.error?.takeIf(String::isNotBlank)
                        ?: latestTestRecord.runtimeDurationNs?.let { "${it / 1_000_000L} ms" }.orEmpty()
                    Card(Modifier.fillMaxWidth().padding(top = 8.dp).testTag("command_test_result_banner")) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    statusLabel,
                                    style = MiuixTheme.textStyles.main,
                                    fontWeight = FontWeight.Medium,
                                    color = if (latestTestRecord.status == RunStatus.SUCCESS) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.error,
                                )
                                if (statusDetail.isNotBlank()) {
                                    Text(statusDetail, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            TextButton("查看结果", { open(Route.Logs(rule.id, actionsOnly = lastRunActionsOnly)) })
                            EditorIcon("Close", "关闭结果提示") { dismissedRecordId = latestTestRecord.id }
                        }
                    }
                }
            }
            if(error.isNotEmpty()) item { HintText(error,true,Modifier.padding(horizontal = 4.dp)) }
            if(!rule.isCommand) {
                commandNodeSection(vm,draft,CapabilityKind.TRIGGER,open,rule,triggerRows,movingNodes,onSort={ orderingKind = it },onTestRun=::startTestRun)
                commandNodeSection(vm,draft,CapabilityKind.CONDITION,open,rule,conditionRows,movingNodes,onSort={ orderingKind = it },onTestRun=::startTestRun)
            }
            commandNodeSection(vm,draft,CapabilityKind.ACTION,open,rule,actionRows,movingNodes,onSort={ orderingKind = it },onTestRun=::startTestRun)
            item(key="command_more_title") { CommandSectionTitle("更多") }
            item { Card { ArrowPreference(title = "外观与进阶选项",summary = "图标、颜色、集合与局部变量",onClick = { open(Route.CommandOptions(key)) }) } }
            item { Spacer(Modifier.height(20.dp)) }
        }
        UnsavedEditDialog(askLeave && LocalEntryActive.current, { editSession.confirmExit.value = false },
            save = ::saveCommand,
            discard = { vm.work { editSession.discard(); kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { back() } } })
        RecoveryDialog(recovery != null && lifecycle == androidx.lifecycle.Lifecycle.State.RESUMED, restore = { scope.launch { try { editSession.restoreRecovery() } catch (e: Exception) { error = e.message.orEmpty() } } },
            discard = { vm.work { editSession.declineRecovery() } }, recovery = recovery)


    }
}
@Composable internal fun HookEditorPage(vm: HukoriViewModel,key: String,back: ()->Unit, triggerId: String = "", actions: @Composable RowScope.() -> Unit = {}, overlay: @Composable () -> Unit = {}, acceptsInput: () -> Boolean = { true }, onValidationError: (String) -> Unit = {}, open: (Route) -> Unit) {
    val draft = rememberDraft(vm,key) { RuleDefinition() }
    val targetTrigger=draft.rule.triggerInstances().firstOrNull{it.id==triggerId.ifBlank{"legacy-hook"}}
    val targetSpec = targetTrigger?.let { hookEditorSpec(NodeFragment(CapabilityKind.TRIGGER, trigger = it)) }
    val hook = targetSpec?.hook ?: HookSpec()
    val permitted by rememberUpdatedState(acceptsInput)
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember(key) { mutableStateOf(true) }
    DisposableEffect(key) { onDispose { alive = false } }
    fun canEdit() = alive && active && permitted() && !draft.session.closed
    fun change(next: HookSpec) {
        if (!canEdit()) return
        draft.update(draft.rule.updateNode(CapabilityKind.TRIGGER, triggerId.ifBlank { "legacy-hook" }) { fragment ->
            val spec = hookEditorSpec(fragment) ?: return@updateNode fragment
            fragment.copy(trigger = requireNotNull(fragment.trigger).copy(spec = spec.copy(hook = next), component = null))
        })
    }
    var parameterTypesText by remember(key, triggerId) { mutableStateOf(hook.parameterTypes.joinToString(", ")) }
    LaunchedEffect(hook.parameterTypes) {
        val parsed = parameterTypesText.split(',').map(String::trim).filter(String::isNotBlank)
        if (parsed != hook.parameterTypes) parameterTypesText = hook.parameterTypes.joinToString(", ")
    }
    var priorityText by remember(key, triggerId) { mutableStateOf(hook.priority.toString()) }
    LaunchedEffect(hook.priority) {
        if (priorityText.trim().toIntOrNull() != hook.priority) priorityText = hook.priority.toString()
    }
    var budgetText by remember(key, triggerId) { mutableStateOf(hook.callbackBudgetMs.toString()) }
    LaunchedEffect(hook.callbackBudgetMs) {
        if (budgetText.trim().toLongOrNull() != hook.callbackBudgetMs) budgetText = hook.callbackBudgetMs.toString()
    }
    val priorityError = remember(priorityText) {
        val trimmed = priorityText.trim()
        when {
            trimmed.isEmpty() -> "请输入整数优先级"
            trimmed == "-" -> "请输入完整的负数优先级"
            trimmed.toIntOrNull() == null -> "优先级需为整数（可为负数）"
            else -> ""
        }
    }
    val budgetError = remember(budgetText) {
        val trimmed = budgetText.trim()
        val parsed = trimmed.toLongOrNull()
        when {
            trimmed.isEmpty() -> "请输入 0–1000 之间的毫秒数"
            parsed == null -> "超限熔断阈值需为非负整数"
            parsed !in 0L..1000L -> "超限熔断阈值范围为 0–1000 毫秒"
            else -> ""
        }
    }
    var appPickerOpen by rememberSaveable(key, triggerId) { mutableStateOf(false) }
    var appQuery by rememberSaveable(key, triggerId) { mutableStateOf("") }
    var appSearchExpanded by remember { mutableStateOf(false) }
    var installedApps by remember { mutableStateOf<List<com.hewei.hukori.data.ApplicationCatalogEntry>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(false) }
    LaunchedEffect(appPickerOpen) {
        if (appPickerOpen && installedApps.isEmpty()) {
            loadingApps = true
            installedApps = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { vm.repo.installedApplications() }.getOrDefault(emptyList())
            }
            loadingApps = false
        }
    }
    val hookInputValidationError = remember(hook.mode, priorityError, budgetError) {
        if (hook.mode != HookMode.MUTATE) ""
        else priorityError.ifEmpty { budgetError }
    }
    LaunchedEffect(hookInputValidationError) { onValidationError(hookInputValidationError) }
    val filteredApps = remember(installedApps, appQuery) {
        if (appQuery.isBlank()) installedApps else installedApps.filter { com.hewei.hukori.store.SearchIndex.matches(it.searchKey, appQuery) }
    }
    val discoverDisabledReason = when {
        hook.packageName.isBlank() -> "请先填写或选择目标应用包名"
        hook.packageName == "android" -> "系统框架（android）不支持应用 DexKit 查找，请直接填写类名与方法名"
        hook.matchString.length < 3 -> "请输入至少 3 个字符的字符串特征以启用 DexKit 查找"
        else -> ""
    }
    PageList("Method Hook",back, actions = actions, overlay = {
        overlay()
        FormDialog(
            show = appPickerOpen,
            title = "选择目标应用",
            scrollHeader = true,
            onDismissRequest = { appPickerOpen = false },
            onDismissFinished = { appSearchExpanded = false },
        ) {
            FormDialogCandidateBody(
                actions = {
                    HukoriDialogButton("取消", { appPickerOpen = false }, Modifier.fillMaxWidth())
                },
                heading = {
                    AppSearchBar(
                        query = appQuery,
                        onQueryChange = { appQuery = it },
                        expanded = appSearchExpanded,
                        onExpandedChange = { appSearchExpanded = it },
                        label = "搜索应用名或包名",
                        onSearch = {},
                        onCancel = { appQuery = ""; appSearchExpanded = false },
                    )
                },
            ) {
                if (loadingApps) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { InfiniteProgressIndicator() }
                } else if (filteredApps.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        HintText(if (installedApps.isEmpty()) "暂无可选应用" else "没有匹配的应用")
                    }
                } else {
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(filteredApps, key = { it.application.packageName }) { entry ->
                            PreferenceSurface {
                                BasicComponent(
                                    title = entry.application.label.ifBlank { entry.application.packageName },
                                    summary = entry.application.packageName,
                                    onClick = {
                                        val pkg = entry.application.packageName
                                        val nextProcess = when {
                                            hook.processName.isBlank() || hook.processName == hook.packageName ||
                                                (hook.packageName == "android" && hook.processName == "system_server") ->
                                                if (pkg == "android") "system_server" else pkg
                                            else -> hook.processName
                                        }
                                        change(hook.copy(packageName = pkg, processName = nextProcess))
                                        appPickerOpen = false
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }) {
        sectionTitle("目标")
        item { FormBlocks { FormFields {
            EditorField("包名",hook.packageName) { change(hook.copy(packageName = it)) }
            EditorField("进程名",hook.processName) { change(hook.copy(processName = it)) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { if (canEdit()) appPickerOpen = true }, modifier = Modifier.weight(1f).testTag("hook_pick_app")) { Text("选择应用") }
                Button(onClick={if(canEdit())vm.work{vm.repo.requestHookScope(hook.packageName){vm.postNotice(it)}}},enabled=hook.packageName.isNotBlank(), modifier = Modifier.weight(1f)){Text("申请框架作用域")}
            }
        } }
        sectionTitle("方法")
        item { FormFields {
            EditorField("类名",hook.className) { change(hook.copy(className = it)) }
            EditorField("方法名",hook.methodName) { change(hook.copy(methodName = it)) }
            EditorField("参数类型（逗号分隔）",parameterTypesText) { raw ->
                parameterTypesText = raw
                val next = raw.split(',').map(String::trim).filter(String::isNotBlank)
                if (next != hook.parameterTypes) change(hook.copy(parameterTypes = next))
            }
            EditorField("返回类型",hook.returnType) { change(hook.copy(returnType = it)) }
        } }
        item { FormPreferences { HukoriDropdownPreference(title = "触发时机",items = listOf("调用前","调用后"),selectedIndex = hook.phase.ordinal,onSelectedIndexChange = { change(hook.copy(phase = Phase.entries[it])) }) } }
        sectionTitle("方法行为")
        item { FormPreferences { FormSwitchPreference(title="同步表达式与方法修改",summary="表达式在原方法线程运行，可修改参数、结果、异常或跳过原方法。",
            checked=hook.mode==HookMode.MUTATE,onCheckedChange={change(hook.copy(mode=if(it)HookMode.MUTATE else HookMode.OBSERVE))}) } }
        item { HukoriReveal(hook.mode==HookMode.MUTATE, scene = HukoriDisclosureScene.FormSection) { FormBlocks {
            FormFields {
                EditorField("执行优先级（数值越大越先执行）", priorityText) { value ->
                    priorityText = value
                    value.trim().toIntOrNull()?.let { parsed ->
                        if (parsed != hook.priority) change(hook.copy(priority = parsed))
                    }
                }
                HukoriReveal(priorityError.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) {
                    HintText(priorityError, true)
                }
                EditorField("超限熔断阈值（毫秒，0 为关闭）", budgetText) { value ->
                    budgetText = value
                    value.trim().toLongOrNull()?.takeIf { it in 0L..1000L }?.let { parsed ->
                        if (parsed != hook.callbackBudgetMs) change(hook.copy(callbackBudgetMs = parsed))
                    }
                }
                HukoriReveal(budgetError.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) {
                    HintText(budgetError, true)
                }
            }
            HintText("超限后停止后续调用；无法强制打断表达式中的阻塞 Java 调用。")
            targetTrigger?.let{HookExpressionLink(vm,key,it,open)}
        } } }
        sectionTitle("查找方法")
        item { FormBlocks {
            EditorField("DexKit 字符串特征",hook.matchString) { change(hook.copy(matchString = it)) }
            Button(onClick = { if(canEdit())vm.discover(hook,::change) },enabled = discoverDisabledReason.isEmpty(),modifier = Modifier.fillMaxWidth()) { Text("查找应用方法") }
            HukoriReveal(discoverDisabledReason.isNotEmpty(), scene = HukoriDisclosureScene.DependentField) {
                HintText(discoverDisabledReason)
            }
        } }
    }
}
@Composable internal fun CommandOptionsPage(vm: HukoriViewModel,key: String,back: ()->Unit,open: (Route)->Unit) {
    val draft = rememberDraft(vm,key) { RuleDefinition() }
    val rule = draft.rule
    val collections by vm.repo.collections.collectAsState()
    var colors by remember { mutableStateOf(false) }
    var variable by remember { mutableStateOf<Pair<String,VariableValue>?>(null) }
    val undo = LocalHukoriUndo.current
    val groupNames = listOf("不属于集合")+collections.filter { it.command == (rule.isCommand) }.map { it.name }
    PageList("外观与进阶选项",back) {
        sectionTitle("外观")
        item { Card {
            ArrowPreference(title = "图标",startAction = { RuleIconGlyph(rule.icon, tint = ruleColor(rule.color), modifier = Modifier.padding(end = 12.dp), size = 28.dp) },onClick = { open(Route.IconPicker(key)) })
            ArrowPreference(title = "颜色",summary = "设置指令卡片的淡彩色调",onClick = { colors = true })
        } }
        sectionTitle("整理")
        item { FormPreferences {
            FormSwitchPreference(title = "置顶",checked = rule.pinned,onCheckedChange = { draft.update(draft.rule.copy(pinned = it)) })
            HukoriDropdownPreference(title = "集合",items = groupNames,selectedIndex = groupNames.indexOf(rule.group).coerceAtLeast(0),onSelectedIndexChange = { draft.update(draft.rule.copy(group = if(it == 0) "" else groupNames[it])) })
        } }
        sectionTitle("局部变量")
        item { FormPreferences {
            rule.locals.entries.forEach { entry ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    BasicComponent(
                        title = entry.key,
                        summary = entry.value.value().toString().take(120),
                        modifier = Modifier.weight(1f).formPreferenceInteraction(),
                        onClick = { variable = entry.key to entry.value },
                    )
                    EditorIcon("Delete", "删除局部变量") {
                        val removedKey = entry.key
                        val removedValue = entry.value
                        val removedIndex = draft.rule.locals.keys.indexOf(removedKey).coerceAtLeast(0)
                        draft.session.transform { current -> current.copy(locals = current.locals - removedKey) }
                        undo?.showUndo("已删除局部变量「$removedKey」", onUndo = {
                            if (!draft.session.closed) {
                                draft.session.transform { current ->
                                    if (removedKey in current.locals) current else {
                                        val entries = current.locals.entries.map { it.key to it.value }.toMutableList()
                                        entries.add(removedIndex.coerceIn(0, entries.size), removedKey to removedValue)
                                        current.copy(locals = linkedMapOf<String, VariableValue>().apply { entries.forEach { (k, v) -> put(k, v) } })
                                    }
                                }
                            }
                        })
                    }
                }
            }
            ArrowPreference(
                title = "添加局部变量",
                summary = if (rule.locals.isEmpty()) "在单次执行期间暂存键值" else "已定义 ${rule.locals.size} 项",
                startAction = { Icon(AppSymbols.Add, null, Modifier.padding(end = 12.dp).size(22.dp), tint = MiuixTheme.colorScheme.primary) },
                onClick = { variable = "" to VariableValue() },
            )
        } }
        sectionTitle("参数")
        item { Card { ArrowPreference(title = "指令参数",summary = "仅此指令使用 / 长期保存普通值或对象实例",onClick = { open(Route.CommandParameters(key)) }) } }
    }
    // Page-scoped hosts live inside the route's Scaffold via the Window variant for options.
    var initialColor by remember { mutableStateOf(rule.color) }
    FormDialog(show = colors, title = "卡片颜色", onDismissRequest = {
        draft.update(draft.rule.copy(color = initialColor))
        colors = false
    }) {
        LaunchedEffect(colors) { if (colors) initialColor = rule.color }
        FormBlocks {
            ColorPalette(color = ruleColor(rule.color), onColorChanged = { color ->
                val hex = "#%06X".format(android.graphics.Color.rgb((color.red*255).toInt(),(color.green*255).toInt(),(color.blue*255).toInt()) and 0xffffff)
                draft.update(draft.rule.copy(color = hex))
            })
            HukoriDialogButton("恢复默认", { draft.update(draft.rule.copy(color = "blue")) }, Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HukoriDialogButton("取消", {
                    draft.update(draft.rule.copy(color = initialColor))
                    colors = false
                }, Modifier.weight(1f))
                HukoriDialogButton("确定", { colors = false }, Modifier.weight(1f), primary = true)
            }
        }
    }
    RetainedPopup(variable) { item,show,finished -> val (name,value) = item
        VariableDialog(name,value,{ variable = null },show,finished) { newName,newValue -> draft.update(draft.rule.copy(locals = (draft.rule.locals-name)+(newName to newValue))); variable = null }
    }
}
