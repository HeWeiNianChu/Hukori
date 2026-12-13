package com.hewei.hukori.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.observePredictiveBack
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import com.hewei.hukori.data.Repository
import com.hewei.hukori.data.StoreConnectionState
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.ui.editor.*
import io.github.rosemoe.sora.lang.completion.snippet.parser.CodeSnippetParser
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.component.EditorAutoCompletion
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.*
import com.hewei.hukori.ui.design.HukoriIconDropdownMenu
import top.yukonga.miuix.kmp.nav.core.*
import top.yukonga.miuix.kmp.overlay.OverlayBottomSheet
import top.yukonga.miuix.kmp.layout.SheetMotion
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Compatibility host for restored old tasks and isolated editor instrumentation. New entries use the main NavDisplay. */
class ScriptEditorActivity : com.hewei.hukori.ImmersiveActivity() {
    private lateinit var session: EditorSession
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as HukoriApplication
        val repo = app.repository
        observePredictiveBack(app.predictiveBack, repo.savedAppearance.filterNotNull().map { it.predictiveBack })
        val key = intent.getStringExtra("draftKey") ?: return finish()
        session = ViewModelProvider(this)[EditorSession::class.java]
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { SoraLanguages.preload(applicationContext) }
                session.initialize(applicationContext, repo, key, intent.getStringExtra("nodeId"), intent.getBooleanExtra("condition", false), intent.getIntExtra("expressionIndex", -1))
                setContent {
                    val appearance by repo.appearance.collectAsStateWithLifecycle()
                    HukoriAppTheme(parseThemeModeOrDefault(appearance.themeMode), parseHexColorOrNull(appearance.accentColorHex), appearance) {
                        val dark = MiuixTheme.colorScheme.background.luminance() < .5f
                        SideEffect { setSystemBarDarkMode(dark) }
                        val stack = rememberNavBackStack<Route>(Route.ScriptEditor(key, intent.getStringExtra("nodeId"), intent.getBooleanExtra("condition", false), intent.getIntExtra("expressionIndex", -1)))
                        val scope = rememberCoroutineScope()
                        fun back() {
                            if (stack.lastOrNull() is Route.ScriptEditor) session.pendingResult.value = null
                            if (stack.size > 1) stack.removeLastOrNull() else scope.launch {
                                if (session.isModified()) session.confirmExit.value=true
                                else {session.discard(); finish()}
                            }
                        }
                        val backMode by app.predictiveBack.mode.collectAsStateWithLifecycle()
                        val direction=androidx.compose.ui.platform.LocalLayoutDirection.current
                        val transition=remember(appearance.swipeBack,direction) {
                            object : top.yukonga.miuix.kmp.nav.transition.NavTransition by top.yukonga.miuix.kmp.nav.transition.NavTransitions.MiuixDefault {
                                override val dismissDirection=if(!appearance.swipeBack) top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection.None
                                    else if(direction==androidx.compose.ui.unit.LayoutDirection.Rtl) top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection.RightToLeft
                                    else top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection.LeftToRight
                            }
                        }
                        val dispatcher=androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner.current!!.navigationEventDispatcher
                        AppearanceNavigation(dispatcher,fallback=!backMode.platformManaged) {
                        NoticeHost(repo.executions.notice) {
                        NavigationInteractionHost(stack.lastOrNull()) {
                        NavDisplay(stack, onBack = ::back, transition=transition, effects = top.yukonga.miuix.kmp.nav.core.NavDisplayEffects(blockInputDuringTransition = false)) {
                            visibleEntry<Route.ScriptEditor> { ScriptEditorPage(session, repo, ::back, { stack.add(Route.ExecutionResult(requestId = it)) }) }
                            visibleEntry<Route.ExecutionResult> { route -> ExecutionResultPage(repo, route, ::back) { step -> scope.launch {
                                session.showRuntimeError(step)?.let { session.navigationTarget.value = it; back() }
                            } } }
                        }
                        }
                        }
                        }
                    }
                }
            } catch (error: Exception) { repo.message.value = error.message.orEmpty(); finish() }
        }
    }
    override fun onStop() { if (::session.isInitialized) session.checkpoint(); super.onStop() }
}

@Composable internal fun ScriptEditorRoute(repo: Repository, route: Route.ScriptEditor, back: () -> Unit, saved: () -> Unit = back, result: (String) -> Unit) {
    val session: EditorSession = viewModel()
    val context = LocalContext.current.applicationContext
    val sessions = LocalEditorSessions.current
    var ready by remember { mutableStateOf(session.initialized) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(route) {
        try {
            withContext(Dispatchers.IO) { SoraLanguages.preload(context) }
            session.initialize(context, repo, route.draftKey, route.nodeId, route.condition, route.expressionIndex, route.triggerId)
            ready = true
        } catch (failure: Exception) { error = failure.message ?: "无法打开编辑器" }
    }
    DisposableEffect(route, session) { sessions[route] = session; onDispose { session.checkpoint() } }
    if (ready) ScriptEditorPage(session, repo, back, result, saved)
    else PageList("编辑器", back) { item { if(error.isNotBlank())HintText(error,true) else LoadingPlaceholder() } }
}

@Composable internal fun ScriptEditorPage(session: EditorSession, repo: Repository, back: () -> Unit, openResult: (String) -> Unit, saved: () -> Unit = back) {
    val node by session.node.collectAsStateWithLifecycle()
    val connected by repo.connection.collectAsStateWithLifecycle()
    val notice by session.notice.collectAsStateWithLifecycle()
    val running by repo.executions.running.collectAsStateWithLifecycle()
    val isRunning = running.containsKey(session.rule.id)
    val diagnostics by session.diagnostics.collectAsStateWithLifecycle()
    val position by session.position.collectAsStateWithLifecycle()
    val undo by session.undoState.collectAsStateWithLifecycle()
    val prefs by session.preferences.collectAsStateWithLifecycle()
    val longLines by session.hasLongLines.collectAsStateWithLifecycle()
    val navigationTarget by session.navigationTarget.collectAsStateWithLifecycle()
    val layoutStore = EditorPreferencesStore.get(LocalContext.current)
    val layout by layoutStore.layout.collectAsStateWithLifecycle()
    val owner = LocalLifecycleOwner.current
    val entryActive = LocalEntryActive.current
    val pendingResult by session.pendingResult.collectAsStateWithLifecycle()
    val submissions by repo.executions.submissions.collectAsStateWithLifecycle()
    val records by repo.executions.records.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var editor by remember { mutableStateOf<CodeEditor?>(null) }
    var panel by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var drawerRequestId by rememberSaveable { mutableStateOf<String?>(null) }
    var resultDrawerOpen by rememberSaveable { mutableStateOf(false) }
    val contextDescriptors by session.contextDescriptors.collectAsStateWithLifecycle()
    val globalVariableNames by session.globalVariableNames.collectAsStateWithLifecycle()
    val askLeave by session.confirmExit.collectAsStateWithLifecycle()
    val recovery by session.command.recovery.collectAsStateWithLifecycle()
    LaunchedEffect(notice) {
        if (notice.isNotBlank()) {
            delay(4000)
            session.notice.value = ""
        }
    }
    fun leaveEditor() {
        scope.launch {
            if (session.isModified()) session.confirmExit.value = true
            else { session.pendingResult.value = null; session.discard(); back() }
        }
    }
    // Clean pages leave the gesture with NavDisplay (or the Activity's system animation).
    // The navigation host also validates the native document at completion.
    LiveEditBackHandler(session.dirty, { session.dirty.value }, enabled = !search && panel.isEmpty() && !resultDrawerOpen, busy = busy) { if(!busy)leaveEditor() }
    val request = submissions[pendingResult]
    val resultRecord = records.firstOrNull { it.id == request?.executionId }
    LaunchedEffect(pendingResult, request?.error, resultRecord?.status, entryActive) {
        val pending = pendingResult ?: return@LaunchedEffect
        if (!entryActive || (request?.error == null &&
                (resultRecord == null || resultRecord.status == RunStatus.RUNNING))) return@LaunchedEffect
        if (session.pendingResult.compareAndSet(pending, null)) {
            drawerRequestId = pending
            resultDrawerOpen = true
        }
    }
    fun work(action: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true
            try { action() } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { session.notice.value = error.message ?: "操作未完成" }
            finally { busy = false }
        }
    }
    // Sheets own their predictive dismissal. Search only consumes back while it is visible.
    TransientBackHandler(!busy && search && panel.isEmpty()) { search = false }
    DisposableEffect(owner, session) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) session.checkpoint() }
        owner.lifecycle.addObserver(observer)
        val subscription = repo.executions.observe()
        onDispose { owner.lifecycle.removeObserver(observer); subscription.close() }
    }
    LaunchedEffect(editor, navigationTarget) { navigationTarget?.let { target -> editor?.let { it.navigate(target); session.navigationTarget.value = null } } }
    HukoriPopupScaffold {
    Scaffold(contentWindowInsets = WindowInsets(0, 0, 0, 0), modifier = Modifier.semantics { testTagsAsResourceId = true }, containerColor = MiuixTheme.colorScheme.background, topBar = {
        Column(Modifier.background(MiuixTheme.colorScheme.surface).windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal))) {
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                BackNavigationIcon(onClick = ::leaveEditor, modifier = Modifier.hukoriContentInteraction(!busy))
                Column(Modifier.weight(1f).padding(start = 12.dp, end = 4.dp)) {
                    Text(node.language.displayName(), style = MiuixTheme.textStyles.headline2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val roleLabel = if (session.isHookExpression) "Hook 表达式" else if (session.isCondition) "条件" else "动作"
                    val subtitle = listOfNotNull(node.editor.name.takeIf(String::isNotBlank), roleLabel, position).joinToString(" / ")
                    Text(subtitle,
                        style = MiuixTheme.textStyles.footnote2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (!session.isHookExpression) {
                    fun threadLabel(t: ScriptThread) = when (t) {
                        ScriptThread.Default -> "默认线程 (Default)"
                        ScriptThread.IO -> "后台线程 (IO)"
                        ScriptThread.UI -> "主线程 (UI)"
                    }
                    fun threadShort(t: ScriptThread) = when (t) {
                        ScriptThread.Default -> "默认"
                        ScriptThread.IO -> "后台"
                        ScriptThread.UI -> "主线程"
                    }
                    HukoriIconDropdownMenu(entry = DropdownEntry(ScriptThread.entries.map { thread ->
                        DropdownItem(threadLabel(thread), enabled = !busy, selected = node.thread == thread,
                            onClick = { session.updateNode(node.copy(thread = thread)) })
                    }), enabled = !busy, cornerRadius = 16.dp, minWidth = 72.dp, minHeight = 40.dp,
                        modifier = Modifier.testTag("editor_thread")) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(threadShort(node.thread), style = MiuixTheme.textStyles.footnote1, maxLines = 1)
                            Icon(AppSymbols.ExpandMore, "切换执行线程", Modifier.size(16.dp))
                        }
                    }
                    Spacer(Modifier.width(6.dp))
                    TopBarIconButton(
                        onClick = {
                            if (isRunning) {
                                session.pendingResult.value = null
                                repo.executions.cancelRule(session.rule.id)
                            } else session.submit()
                        },
                        icon = if (isRunning) controlIcon("material:Stop") else AppSymbols.Play,
                        contentDescription = if (isRunning) "停止运行" else "运行",
                        enabled = !busy,
                        modifier = Modifier.testTag("editor_run"),
                    )
                }
                HukoriIconDropdownMenu(
                    entries = listOf(
                        DropdownEntry(
                            listOf(
                                hukoriMenuItem("上下文与变量", controlIcon("material:DataObject")) { panel = "variables" },
                                hukoriMenuItem("编辑器设置", AppSymbols.Settings) { panel = "editor_settings" },
                                hukoriMenuItem("快捷栏设置", AppSymbols.Tune) { panel = "shortcut_settings" },
                            ),
                        ),
                    ),
                    enabled = !busy,
                    topBarButton = true,
                    modifier = Modifier.testTag("editor_more"),
                ) {
                    Icon(AppSymbols.More, "更多选项", Modifier.size(26.dp), tint = MiuixTheme.colorScheme.onSurface)
                }
                TopBarIconButton(
                    onClick = { work { session.save(); session.pendingResult.value = null; saved() } },
                    icon = AppSymbols.Ok,
                    contentDescription = "保存节点",
                    enabled = !busy,
                    modifier = Modifier.testTag("editor_save"),
                )
            }
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.surfaceContainer).padding(padding).consumeWindowInsets(padding)
            .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal)).imePadding()) {
            com.hewei.hukori.ui.design.HukoriReveal(search, scene = HukoriDisclosureScene.FormSection) { EditorSearch(editor, !busy, onSearchActive={session.searchHighlight.value=it}) { search = false } }
            SoraEditor(session, !busy, Modifier.weight(1f).fillMaxWidth()) { editor = it }
            if (longLines && prefs.wordwrap) HintText("超长行已使用横向滚动", modifier = Modifier.padding(horizontal = 12.dp))
            if (connected != StoreConnectionState.CONNECTED) HintText("系统存储暂未连接，保存将写入本地编辑草稿", modifier = Modifier.padding(horizontal = 12.dp))
            if (notice.isNotBlank()) Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(Modifier.weight(1f)) { HintText(notice) }
                EditorIcon("Close", "关闭提示") { session.notice.value = "" }
            }
            if (diagnostics.isNotEmpty()) Row(Modifier.fillMaxWidth().formPreferenceInteraction().clickable { panel = "diagnostics" }.padding(horizontal = 12.dp, vertical = 6.dp)) {
                HintText("${diagnostics.size} 项诊断 / ${diagnostics.first().line}:${diagnostics.first().column}  ${diagnostics.first().message.take(80)}", diagnostics.any { !it.warning })
            }
            Column(Modifier.background(MiuixTheme.colorScheme.surfaceContainer)
                .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)).testTag("editor_shortcut_panel").noticeObstruction()) {
                ShortcutGrid(layout.visibleActions, layout.actionRows) { id, modifier ->
                    val action = EditorShortcut.valueOf(id)
                    val enabled = !busy && when (action) {
                        EditorShortcut.UNDO -> undo.first
                        EditorShortcut.REDO -> undo.second
                        EditorShortcut.PREVIOUS_PLACEHOLDER, EditorShortcut.NEXT_PLACEHOLDER -> editor?.snippetController?.isInSnippet() == true
                        else -> editor != null
                    }
                    ShortcutCell(action.title, action.icon(), text = action.shortLabel(), enabled = enabled, selected = action == EditorShortcut.SEARCH && search, height = ShortcutRowHeight, modifier = modifier.testTag("editor_shortcut_$id")) {
                        when (action) {
                            EditorShortcut.UNDO -> editor?.undo()
                            EditorShortcut.REDO -> editor?.redo()
                            EditorShortcut.SEARCH -> search = !search
                            EditorShortcut.GOTO -> panel = "goto"
                            EditorShortcut.COMMENT -> editor?.toggleLineComment(node.language)
                            EditorShortcut.SNIPPETS -> panel = "snippets"
                            EditorShortcut.COMPLETION -> editor?.getComponent(EditorAutoCompletion::class.java)?.requireCompletion()
                            EditorShortcut.INDENT -> editor?.indentOrCommitTab()
                            EditorShortcut.UNINDENT -> editor?.unindentSelection()
                            EditorShortcut.PREVIOUS_PLACEHOLDER -> editor?.snippetController?.shiftToPreviousTabStop()
                            EditorShortcut.NEXT_PLACEHOLDER -> editor?.snippetController?.shiftToNextTabStop()
                        }
                        editor?.let { session.undoState.value = it.canUndo() to it.canRedo() }
                    }
                }
                ShortcutGrid(layout.visibleCharacters, layout.characterRows) { symbol, modifier ->
                    ShortcutCell("输入 $symbol", text = symbol, character = true, enabled = !busy, height = ShortcutRowHeight, modifier = modifier) { editor?.commitText(symbol, false, true) }
                }
            }
        }
        DiscardNodeDialog(
            show = askLeave && entryActive,
            keep = { session.confirmExit.value = false },
            save = { session.confirmExit.value = false; work { session.save(); session.pendingResult.value = null; saved() } },
            discard = { work { session.discard(); session.pendingResult.value = null; back() } },
        )
        RecoveryDialog(recovery != null && entryActive,
            restore = { work { session.restoreRecovery() } }, discard = { work { session.command.declineRecovery() } }, recovery = recovery)
        EditorGoToDialog(panel == "goto", editor) { panel = "" }
        val drawerSub = drawerRequestId?.let(submissions::get)
        val drawerRec = drawerSub?.executionId?.let { id -> records.firstOrNull { it.id == id } }
        val resultGlass = rememberPopupGlass(resultDrawerOpen)
        OverlayBottomSheet(
            motion = if (resultGlass) SheetMotion.Glass else SheetMotion.Default,
            surface = if (resultGlass) top.yukonga.miuix.kmp.glass.glassBottomSheetSurface(glassBackdrop(LocalOverlayBackdrop.current), stroke = glassStroke(top.yukonga.miuix.kmp.glass.GlassBottomSheetDefaults.stroke())) else null,
            show = resultDrawerOpen,
            title = "运行结果",
            onDismissRequest = { resultDrawerOpen = false },
        ) {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 480.dp).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp).padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (session.rule.triggerInstances().isNotEmpty()) {
                    HintText("当前为单节点测试运行，不携带触发器事件上下文；依赖触发器字段的脚本可能读取到空值。")
                }
                val err = drawerSub?.error ?: drawerRec?.error
                val statusLabel = when (drawerRec?.status) {
                    RunStatus.SUCCESS -> if (session.isCondition) "条件通过（真）" else "执行成功"
                    RunStatus.NOT_MATCHED -> "条件未满足（假）"
                    RunStatus.CANCELLED -> "已停止"
                    RunStatus.TIMED_OUT -> "执行超时"
                    RunStatus.UNAVAILABLE -> "运行环境不可用"
                    RunStatus.FAILED -> "执行失败"
                    else -> if (!err.isNullOrBlank()) "执行失败" else "执行完成"
                }
                val duration = drawerRec?.runtimeDurationNs?.let { " / ${it / 1_000_000L} ms" }.orEmpty()
                Text("$statusLabel$duration", style = MiuixTheme.textStyles.headline2, color = if (drawerRec?.status == RunStatus.SUCCESS) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.error)
                if (!err.isNullOrBlank()) HintText(err, true)
                val step = drawerRec?.steps?.firstOrNull()
                if (step != null && step.output.isNotEmpty()) {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            MetaText("输出")
                            step.output.forEach { (k, v) -> Text("$k = $v", style = MiuixTheme.textStyles.footnote1) }
                        }
                    }
                }
                if (!drawerRec?.logs.isNullOrEmpty()) {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            MetaText("日志")
                            Text(drawerRec!!.logs.joinToString("\n").take(1500), style = MiuixTheme.textStyles.footnote1)
                        }
                    }
                }
                val stepDiag = step?.diagnostic
                if (stepDiag != null) {
                    Button(
                        onClick = {
                            scope.launch {
                                session.showRuntimeError(step)?.let { diag ->
                                    resultDrawerOpen = false
                                    editor?.takeUnless { it.isReleased }?.navigate(diag)
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("定位到出错行（${stepDiag.line}:${stepDiag.column}）") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("关闭", { resultDrawerOpen = false }, Modifier.weight(1f))
                    drawerRequestId?.let { reqId ->
                        HukoriDialogButton("展开全屏", { resultDrawerOpen = false; openResult(reqId) }, Modifier.weight(1f), primary = true)
                    }
                }
            }
        }
        RetainedPopup(panel.takeIf { it.isNotEmpty() && it != "goto" }) { kind, show, finished ->
            val action = rememberPopupAction(show)
            val problems = rememberPopupSnapshot(show, diagnostics)
            val glass = rememberPopupGlass(show)
            var varQuery by remember(kind, show) { mutableStateOf("") }
            var varSearchExpanded by remember(kind, show) { mutableStateOf(false) }
            val sheetTitle = when (kind) {
                "snippets" -> "代码片段"
                "diagnostics" -> "诊断"
                "variables" -> "上下文与变量"
                "editor_settings" -> "编辑器设置"
                "shortcut_settings" -> "快捷栏设置"
                else -> ""
            }
            OverlayBottomSheet(motion = if (glass) SheetMotion.Glass else SheetMotion.Default, surface = if (glass) top.yukonga.miuix.kmp.glass.glassBottomSheetSurface(glassBackdrop(LocalOverlayBackdrop.current), stroke = glassStroke(top.yukonga.miuix.kmp.glass.GlassBottomSheetDefaults.stroke())) else null, show = show, title = sheetTitle, onDismissRequest = { action.execute { panel = "" } },
                onDismissFinished = { action.finish(); finished() }) {
                Column(Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 24.dp)) {
                    when (kind) {
                        "snippets" -> SoraLanguages.snippets(node.language, session.isHookExpression).forEach { (label, source) -> BasicComponent(title = label, modifier = Modifier.formPreferenceInteraction(), onClick = {
                            if (action.execute { editor?.takeUnless { it.isReleased }?.let { it.snippetController.startSnippet(it.cursor.left, CodeSnippetParser.parse(source)) } }) panel = ""
                        }) }
                        "diagnostics" -> problems.forEach { problem -> BasicComponent(title = "${problem.line}:${problem.column}", summary = problem.message, modifier = Modifier.formPreferenceInteraction(),
                            onClick = { if (action.execute { editor?.takeUnless { it.isReleased }?.navigate(problem) }) panel = "" }) }
                        "variables" -> {
                            fun insertCode(snippet: String) {
                                if (action.execute { editor?.takeUnless { it.isReleased }?.commitText(snippet, false, true) }) panel = ""
                            }
                            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                AppSearchBar(
                                    query = varQuery,
                                    onQueryChange = { varQuery = it },
                                    expanded = varSearchExpanded,
                                    onExpandedChange = { varSearchExpanded = it },
                                    label = "搜索变量名或说明",
                                    onSearch = {},
                                    onCancel = { varQuery = ""; varSearchExpanded = false },
                                )
                                val q = varQuery.trim()
                                val filteredCtx = contextDescriptors.filter { q.isEmpty() || it.key.contains(q, true) || it.description.contains(q, true) }
                                val filteredGlobals = globalVariableNames.filter { q.isEmpty() || it.contains(q, true) }
                                val paramNames = (session.rule.parameters.keys + session.rule.commandParameters.keys).distinct().filter { q.isEmpty() || it.contains(q, true) }
                                val localNames = session.rule.locals.keys.sorted().filter { q.isEmpty() || it.contains(q, true) }
                                if (filteredCtx.isNotEmpty()) {
                                    MetaText("上游上下文变量")
                                    filteredCtx.forEach { field ->
                                        val insertText = if (node.language == Language.SHELL) field.expression else field.key
                                        BasicComponent(
                                            title = field.key,
                                            summary = listOf(field.type, field.description.lines().firstOrNull(String::isNotBlank).orEmpty()).filter(String::isNotBlank).joinToString(" / "),
                                            modifier = Modifier.formPreferenceInteraction(),
                                            onClick = { insertCode(insertText) },
                                        )
                                    }
                                }
                                if (filteredGlobals.isNotEmpty()) {
                                    MetaText("全局变量")
                                    filteredGlobals.forEach { name ->
                                        val insertText = if (node.language == Language.SHELL) "globalVarOf\$$name" else "hukori.getGlobalVar(\"$name\")"
                                        BasicComponent(title = name, summary = insertText, modifier = Modifier.formPreferenceInteraction(), onClick = { insertCode(insertText) })
                                    }
                                }
                                if (paramNames.isNotEmpty()) {
                                    MetaText("指令参数")
                                    paramNames.forEach { name ->
                                        val insertText = if (node.language == Language.SHELL) "argOf\$$name" else "hukori.getCommandParam(\"$name\")"
                                        BasicComponent(title = name, summary = insertText, modifier = Modifier.formPreferenceInteraction(), onClick = { insertCode(insertText) })
                                    }
                                }
                                if (localNames.isNotEmpty()) {
                                    MetaText("局部变量")
                                    localNames.forEach { name ->
                                        val insertText = if (node.language == Language.SHELL) "localVarOf\$$name" else name
                                        BasicComponent(title = name, summary = "localVarOf\$$name", modifier = Modifier.formPreferenceInteraction(), onClick = { insertCode(insertText) })
                                    }
                                }
                                if (filteredCtx.isEmpty() && filteredGlobals.isEmpty() && paramNames.isEmpty() && localNames.isEmpty()) {
                                    HintText("没有匹配的上下文或变量")
                                }
                            }
                        }
                        "editor_settings" -> Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            NumberSetting("字体大小（sp）", prefs.textSize.toFloat(), 10f..28f) { session.updatePreferences(prefs.copy(textSize = it.toInt())) }
                            NumberSetting("缩进空格数", prefs.tabWidth.toFloat(), 2f..8f) { session.updatePreferences(prefs.copy(tabWidth = it.toInt())) }
                            FormPreferences {
                                FormSwitchPreference("自动换行", checked = prefs.wordwrap, onCheckedChange = { session.updatePreferences(prefs.copy(wordwrap = it)) })
                                FormSwitchPreference("显示行号", checked = prefs.lineNumbers, onCheckedChange = { session.updatePreferences(prefs.copy(lineNumbers = it)) })
                                FormSwitchPreference("使用 Tab 字符缩进", checked = prefs.useTabs, onCheckedChange = { session.updatePreferences(prefs.copy(useTabs = it)) })
                                FormSwitchPreference("显示空白符", checked = prefs.whitespace, onCheckedChange = { session.updatePreferences(prefs.copy(whitespace = it)) })
                                FormSwitchPreference("顶部吸顶代码块", checked = prefs.stickyScroll, onCheckedChange = { session.updatePreferences(prefs.copy(stickyScroll = it)) })
                                FormSwitchPreference("缩略图导航", checked = prefs.minimap, onCheckedChange = { session.updatePreferences(prefs.copy(minimap = it)) })
                            }
                        }
                        "shortcut_settings" -> Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            FormPreferences {
                                FormSwitchPreference("显示快捷操作栏", checked = layout.showActions, onCheckedChange = { layoutStore.updateLayout(layout.copy(showActions = it)) })
                                FormSwitchPreference("显示快捷符号栏", checked = layout.showCharacters, onCheckedChange = { layoutStore.updateLayout(layout.copy(showCharacters = it)) })
                            }
                            NumberSetting("操作栏行数", layout.actionRows.toFloat(), 1f..3f) { layoutStore.updateLayout(layout.copy(actionRows = it.toInt())) }
                            NumberSetting("符号栏行数", layout.characterRows.toFloat(), 1f..3f) { layoutStore.updateLayout(layout.copy(characterRows = it.toInt())) }
                            HukoriDialogButton("恢复默认快捷栏", { layoutStore.updateLayout(layout.resetArrangement()) }, Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
    }
}
