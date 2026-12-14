package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriIconDropdownMenu

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.ui.design.glass.*
import com.hewei.hukori.ui.icons.IconRegistry
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.anim.folmeSpring
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.menu.*
import top.yukonga.miuix.kmp.overlay.*
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

internal const val COMMAND_SORT_NAME = "NAME"
internal const val COMMAND_SORT_CREATED = "CREATED"
internal const val COMMAND_SORT_UPDATED = "UPDATED"
internal const val COMMAND_SORT_ENABLED = "ENABLED"

internal fun normalizeCommandSort(raw: String, command: Boolean): String = when (raw.uppercase()) {
    COMMAND_SORT_NAME -> COMMAND_SORT_NAME
    COMMAND_SORT_UPDATED -> COMMAND_SORT_UPDATED
    COMMAND_SORT_ENABLED -> if (command) COMMAND_SORT_CREATED else COMMAND_SORT_ENABLED
    else -> COMMAND_SORT_CREATED
}

private data class WatchedRuleRun(
    val name: String,
    val launchedAt: Long,
    val priorRecordId: String?,
    val seenRunning: Boolean = false,
    val finishedAt: Long? = null,
)

private val COLLECTION_COLORS = listOf(
    "blue" to "主题蓝",
    "teal" to "青绿",
    "green" to "翠绿",
    "orange" to "暖橙",
    "pink" to "玫红",
    "purple" to "紫罗兰",
    "gray" to "中性灰",
)

internal fun ruleIcon(name: String) = IconRegistry.resolve(name)
internal fun controlIcon(name: String) = com.hewei.hukori.ui.design.hukoriControlIcon(name) ?: ruleIcon(name)
internal fun menuItem(text: String, icon: ImageVector, enabled: Boolean = true, selected: Boolean = false, click: () -> Unit) =
    com.hewei.hukori.ui.design.hukoriMenuItem(text = text, icon = icon, enabled = enabled, selected = selected, onClick = click)

/** Page data belongs to the shell, outside the lazy pager's content lifetime.
 * Only lightweight selection/scroll/query go into SavedState; cards stay in memory.
 */
@Stable internal class CommandGridMemory {
    val rules = mutableStateOf(emptyList<RuleDefinition>())
    val homeRules = mutableStateOf(emptyList<RuleDefinition>())
    val homeTotal = mutableLongStateOf(0)
    val homeCursor = mutableStateOf(com.google.protobuf.ByteString.EMPTY)
    val loadedQuery = mutableStateOf<com.hewei.hukori.store.proto.StoreProto.Query?>(null)
    val total = mutableLongStateOf(0)
    val cursor = mutableStateOf(com.google.protobuf.ByteString.EMPTY)
    val counts = mutableStateOf(emptyMap<String, Long>())
    var loadedIdentity: Triple<com.hewei.hukori.store.proto.StoreProto.Query, Long, StoreConnectionState>? = null
    var seededSignature: String? = null
    val initialQueryDone = mutableStateOf(false)
}

@Composable internal fun CommandGrid(
    vm: HukoriViewModel,
    command: Boolean,
    open: (Route) -> Unit,
    memory: CommandGridMemory = remember(command) { CommandGridMemory() },
    onSwitchTab: (Int) -> Unit = {},
    reselectSignal: Int = 0,
) {
    val generation by vm.repo.generation.collectAsState()
    val connection by vm.repo.connection.collectAsState()
    val runtimeState by vm.state.collectAsState()
    val collections by vm.repo.collections.collectAsState()
    val prefs by (if(command) vm.repo.directLayout else vm.repo.autoLayout).collectAsState()
    val runs by vm.executions.running.collectAsState()
    val records by vm.records.collectAsState()
    val context = LocalContext.current
    val shortcuts = remember { ShortcutActions(context,vm.repo) }
    var dynamicIds by remember { mutableStateOf(emptySet<String>()) }
    val active = LocalPageActive.current && LocalEntryActive.current
    if (command && active) {
        androidx.activity.compose.ReportDrawnWhen {
            memory.seededSignature != null || memory.initialQueryDone.value || memory.homeRules.value.isNotEmpty()
        }
    }
    LaunchedEffect(active, shortcuts) {
        if (active) {
            withFrameNanos { }
            dynamicIds = withContext(Dispatchers.IO) {
                ensureActive()
                shortcuts.dynamicIds()
            }
        }
    }
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var searchVisible by rememberSaveable { mutableStateOf(false) }
    var selected by rememberSaveable { mutableStateOf(listOf<String>()) }
    var addOpen by rememberSaveable { mutableStateOf(false) }
    var deleteIds by remember { mutableStateOf<Set<String>?>(null) }
    var pendingDeleteRuleIds by remember { mutableStateOf(emptySet<String>()) }
    var pendingDeleteCollectionIds by remember { mutableStateOf(emptySet<String>()) }
    var movingIds by remember { mutableStateOf<Set<String>?>(null) }
    var pendingMoveAfterCreateIds by remember { mutableStateOf<Set<String>?>(null) }
    var editCollection by remember { mutableStateOf<CommandCollection?>(null) }
    val undo = LocalHukoriUndo.current
    val watchedRuns = remember { mutableStateMapOf<String, WatchedRuleRun>() }
    var otherKindRules by remember { mutableStateOf<List<RuleDefinition>>(emptyList()) }
    var otherKindTotal by remember { mutableLongStateOf(0L) }
    var importText by rememberSaveable { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<ImportPreview?>(null) }
    val resourceOwner=remember(preview) { GestureImportResources(preview) }
    DisposableEffect(resourceOwner) { onDispose { resourceOwner.close() } }
    var importAlive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { importAlive=false } }
    var importError by remember { mutableStateOf("") }
    var displayText by remember { mutableStateOf<Pair<String,String>?>(null) }
    val bottom = LocalFloatingBarInset.current
    val grid = rememberLazyStaggeredGridState()
    val searchGrid = rememberLazyStaggeredGridState()
    LaunchedEffect(reselectSignal) {
        if (reselectSignal <= 0) return@LaunchedEffect
        when {
            searchVisible -> {
                searchVisible = false
                query = ""
            }
            prefs.group != "全部" -> {
                vm.repo.setLayout(command, prefs.copy(group = "全部"))
                grid.animateScrollToItem(0)
            }
            else -> grid.animateScrollToItem(0)
        }
    }
    var revealId by remember { mutableStateOf<String?>(null) }
    var revealPinned by remember { mutableStateOf(false) }
    var highlightedId by remember { mutableStateOf<String?>(null) }
    val source = rememberHukoriBackdrop()
    fun uiTask(action: ()->Unit) { vm.work { action() } }
    fun createRuleInCurrentGroup() {
        val targetGroup = prefs.group.takeUnless { it in listOf("全部", "置顶") }.orEmpty()
        if (targetGroup.isEmpty()) {
            open(Route.Editor("", command))
            return
        }
        val key = if (command) "new-command" else "new-rule"
        vm.work {
            if (vm.repo.edits.find(key) == null) {
                vm.repo.edits.open(
                    key,
                    newCommandDefinition(command).copy(group = targetGroup),
                    stored = false,
                )
            }
            withContext(Dispatchers.Main) { open(Route.Editor("", command)) }
        }
    }
    fun launchRuleExecution(rule: RuleDefinition, actionsOnly: Boolean) {
        val currentRun = runs[rule.id]
        if (currentRun?.unknown == true) {
            val execId = currentRun.executionId
            if (!execId.isNullOrBlank()) open(Route.ExecutionResult("", execId, actionsOnly))
            else open(Route.Logs(rule.id, actionsOnly))
            return
        }
        if (currentRun == null) {
            val priorRecordId = records.firstOrNull { it.ruleId == rule.id }?.id
            watchedRuns[rule.id] = WatchedRuleRun(
                name = rule.name.ifBlank { "未命名指令" },
                launchedAt = System.currentTimeMillis(),
                priorRecordId = priorRecordId,
            )
        }
        vm.executions.runStored(rule.id, actionsOnly = actionsOnly)
    }
    LaunchedEffect(runs, records) {
        if (watchedRuns.isEmpty()) return@LaunchedEffect
        val now = System.currentTimeMillis()
        watchedRuns.keys.toList().forEach { ruleId ->
            val watched = watchedRuns[ruleId] ?: return@forEach
            if (ruleId in runs) {
                if (!watched.seenRunning || watched.finishedAt != null) {
                    watchedRuns[ruleId] = watched.copy(seenRunning = true, finishedAt = null)
                }
                return@forEach
            }
            val record = records.firstOrNull {
                it.ruleId == ruleId &&
                    it.status != RunStatus.RUNNING &&
                    it.id != watched.priorRecordId &&
                    it.startedAt >= watched.launchedAt - 2_000L
            }
            if (record != null) {
                watchedRuns.remove(ruleId)
                val ruleName = watched.name
                when (record.status) {
                    RunStatus.SUCCESS -> vm.postNotice("「$ruleName」执行完成", actionLabel = "查看结果") {
                        open(Route.ExecutionResult("", record.id, !command))
                    }
                    RunStatus.FAILED -> vm.postNotice(
                        "「$ruleName」执行失败${record.error?.take(36)?.let { "：$it" }.orEmpty()}",
                        actionLabel = "查看结果",
                    ) { open(Route.ExecutionResult("", record.id, !command)) }
                    RunStatus.TIMED_OUT -> vm.postNotice("「$ruleName」执行超时", actionLabel = "查看结果") {
                        open(Route.ExecutionResult("", record.id, !command))
                    }
                    RunStatus.CANCELLED -> vm.postNotice("已停止「$ruleName」")
                    RunStatus.NOT_MATCHED, RunStatus.SKIPPED -> vm.postNotice("「$ruleName」未满足运行条件", actionLabel = "查看结果") {
                        open(Route.ExecutionResult("", record.id, !command))
                    }
                    RunStatus.UNAVAILABLE -> vm.postNotice("「$ruleName」状态未知", actionLabel = "查看记录") {
                        open(Route.Logs(ruleId, !command))
                    }
                    RunStatus.RUNNING -> Unit
                }
            } else if (watched.finishedAt == null) {
                watchedRuns[ruleId] = watched.copy(finishedAt = now)
            } else if (now - watched.finishedAt > 10_000L || (!watched.seenRunning && now - watched.launchedAt > 15_000L)) {
                watchedRuns.remove(ruleId)
            }
        }
    }
    LaunchedEffect(prefs.group) {
        if (selected.isNotEmpty()) selected = emptyList()
    }
    fun import(load: ()->ImportPreview) {
        if(!importAlive || importing)return
        addOpen = false; importing = true; importError = ""
        scope.launch {
            try { val loaded = loadGesturePreview(load); if(importAlive) preview=loaded else GesturePackage.discard(loaded) }
            catch(cancelled: CancellationException) { throw cancelled }
            catch(e: Exception) { importError = e.message ?: "无法读取指令" }
            finally { importing = false }
        }
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri != null) {
            import { ShareActions.readPreview(context,uri) }
        }
    }
    val canonicalSort = remember(prefs.sort, command) { normalizeCommandSort(prefs.sort, command) }
    val querySpec = remember(command, canonicalSort, prefs.reverse, prefs.enabledOnly, prefs.group, query, searchVisible) {
        com.hewei.hukori.store.proto.StoreProto.Query.newBuilder().setKind(if(command) 1 else 2).setLimit(50)
            .setSort(when(canonicalSort){COMMAND_SORT_NAME->1;COMMAND_SORT_UPDATED->2;COMMAND_SORT_ENABLED->4;else->3})
            .setReverse(prefs.reverse).setEnabledOnly(!command && prefs.enabledOnly)
            .setText(if(searchVisible)query else "")
            .setPinnedOnly(!searchVisible && prefs.group=="置顶")
            .setFilterGroup(!searchVisible && (prefs.group !in listOf("全部","置顶") || prefs.group=="全部"))
            .setGroup(if(prefs.group=="全部") "" else prefs.group).build()
    }
    var rules by memory.rules
    var homeRules by memory.homeRules
    var homeTotal by memory.homeTotal
    var homeCursor by memory.homeCursor
    var loadedQuery by memory.loadedQuery
    var total by memory.total
    var cursor by memory.cursor
    var loading by remember { mutableStateOf(false) }
    var listError by remember { mutableStateOf("") }
    var pageEpoch by remember { mutableIntStateOf(0) }
    var loadMoreJob by remember { mutableStateOf<Job?>(null) }
    val groups = remember(collections,command) { collections.filter { it.command==command }.sortedBy { it.order } }
    var counts by memory.counts
    val homeSig = remember(prefs, command) { StartupSnapshotStore.homeSignature(prefs, command) }
    LaunchedEffect(active,querySpec,generation,connection,searchVisible) {
        val epoch=++pageEpoch
        loadMoreJob?.cancel()
        loadMoreJob=null
        loading=false
        if (!active) return@LaunchedEffect
        val identity = Triple(querySpec, generation, connection)
        if (memory.loadedIdentity == identity) return@LaunchedEffect
        if (!searchVisible && connection == StoreConnectionState.CONNECTING && memory.seededSignature == homeSig) {
            // Frame-1 snapshot already matches the requested home view; wait for live store connection or cache fallback.
            return@LaunchedEffect
        }
        loading=true;listError=""
        if (searchVisible && query.isBlank()) {
            // Keep home list visible beneath the search bar (Mishka float-up behavior).
            rules = homeRules; cursor = homeCursor; total = homeTotal; loading = false
            loadedQuery = querySpec
            memory.loadedIdentity = identity
            return@LaunchedEffect
        }
        try {
            if(searchVisible)kotlinx.coroutines.delay(150)
            val page=withContext(Dispatchers.IO){ensureActive();vm.repo.query(querySpec)}
            if(epoch==pageEpoch){
                memory.loadedIdentity = identity
                loadedQuery=querySpec;rules=page.cardsList.map(com.hewei.hukori.store.RuleCodec::summary);cursor=page.nextCursor;total=page.total
                if (!searchVisible) {
                    homeRules = rules; homeTotal = total; homeCursor = cursor
                    memory.seededSignature = homeSig
                    memory.initialQueryDone.value = true
                    if (connection == StoreConnectionState.CONNECTED || connection == StoreConnectionState.READ_ONLY_CACHE || connection == StoreConnectionState.READ_ONLY_RECOVERY) {
                        vm.repo.rememberHome(command, CachedHomePage(homeSig, total, rules, counts))
                    }
                }
            }
        } catch(e:Exception){if(e is kotlinx.coroutines.CancellationException)throw e;listError=e.message.orEmpty()}
        finally{if(epoch==pageEpoch)loading=false}
    }
    LaunchedEffect(active, searchVisible, query, generation, connection, command) {
        if (!active || !searchVisible || query.isBlank()) {
            otherKindRules = emptyList()
            otherKindTotal = 0L
            return@LaunchedEffect
        }
        delay(180)
        runCatching {
            val otherSpec = com.hewei.hukori.store.proto.StoreProto.Query.newBuilder()
                .setKind(if (command) 2 else 1)
                .setLimit(6)
                .setSort(3)
                .setText(query)
                .build()
            withContext(Dispatchers.IO) { ensureActive(); vm.repo.query(otherSpec) }
        }.onSuccess { page ->
            otherKindRules = page.cardsList.map(com.hewei.hukori.store.RuleCodec::summary)
            otherKindTotal = page.total
        }.onFailure {
            if (it is CancellationException) throw it
            otherKindRules = emptyList()
            otherKindTotal = 0L
        }
    }
    LaunchedEffect(active,groups,generation,connection,prefs.enabledOnly) {
        if (!active) return@LaunchedEffect
        if (groups.isEmpty()) {
            if (counts.isNotEmpty()) counts = emptyMap()
            return@LaunchedEffect
        }
        if (connection == StoreConnectionState.CONNECTING && memory.seededSignature == homeSig && counts.isNotEmpty()) {
            return@LaunchedEffect
        }
        val nextCounts = withContext(Dispatchers.IO) {
            groups.associate { group ->
                ensureActive()
                val total=try {
                    vm.repo.query(querySpec.toBuilder().clearCursor().clearText().setPinnedOnly(false)
                        .setFilterGroup(true).setGroup(group.name).setLimit(1).build()).total
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { 0L }
                group.name to total
            }
        }
        counts = nextCounts
        if (!searchVisible && (memory.initialQueryDone.value || homeRules.isNotEmpty()) &&
            (connection == StoreConnectionState.CONNECTED || connection == StoreConnectionState.READ_ONLY_CACHE || connection == StoreConnectionState.READ_ONLY_RECOVERY)) {
            vm.repo.rememberHome(command, CachedHomePage(homeSig, homeTotal, homeRules, nextCounts))
        }
    }
    fun loadMore() {
        if(!active || loading || loadedQuery != querySpec || cursor.isEmpty || (searchVisible && query.isBlank()))return
        val epoch=pageEpoch;val request=querySpec.toBuilder().setCursor(cursor).build();loading=true
        loadMoreJob=scope.launch {
            try {val page=withContext(Dispatchers.IO){ensureActive();vm.repo.query(request)};if(epoch==pageEpoch){
                rules=rules+page.cardsList.map(com.hewei.hukori.store.RuleCodec::summary);cursor=page.nextCursor
                if (!searchVisible) { homeRules = rules; homeCursor = cursor }
            }}
            catch(e:Exception){if(e is kotlinx.coroutines.CancellationException)throw e;listError=e.message.orEmpty()}
            finally{if(epoch==pageEpoch){loading=false;loadMoreJob=null}}
        }
    }
    LaunchedEffect(active, revealId, rules, homeRules, loading, searchVisible) {
        if (!active) return@LaunchedEffect
        val id=revealId ?: return@LaunchedEffect
        if(loading)return@LaunchedEffect
        val values=if(searchVisible)rules else homeRules
        val index=values.indexOfFirst { it.id==id && it.pinned==revealPinned }
        if(index>=0) {
            val collectionsBefore=if(!searchVisible && prefs.group=="全部")groups.size else 0
            (if(searchVisible)searchGrid else grid).animateScrollToItem(index+collectionsBefore)
            highlightedId=id; revealId=null
        } else if(!cursor.isEmpty)loadMore()
    }
    LaunchedEffect(highlightedId) { if(highlightedId!=null) { delay(1000); highlightedId=null } }
    LaunchedEffect(active) { if(!active) addOpen = false }
    TransientBackHandler(active && (addOpen || selected.isNotEmpty() || prefs.group !in listOf("全部","置顶")) && !searchVisible) {
        when { addOpen -> addOpen = false; selected.isNotEmpty() -> selected = emptyList(); else -> vm.repo.setLayout(command,prefs.copy(group = "全部")) }
    }
    fun saveCollection(group: CommandCollection) { vm.work { vm.repo.saveCollection(group) } }
    fun entries(rule: RuleDefinition): List<DropdownEntry> {
        val dynamic = if(command) rule.id in dynamicIds else false
        val list = mutableListOf(
            menuItem(if(rule.pinned) "取消置顶" else "置顶",controlIcon("material:PushPin")) { vm.work {
                vm.repo.editRule(rule.id) { it.copy(pinned = !it.pinned) }
                withContext(Dispatchers.Main) { revealPinned=!rule.pinned; revealId=rule.id }
            } },
            menuItem("选择",controlIcon("material:SelectAll")) { selected = listOf(rule.id) })
        if(command) {
            list += menuItem("创建桌面快捷",controlIcon("material:AddToHomeScreen")) { uiTask { shortcuts.pin(rule) } }
            if (dynamic) {
                list += menuItem("移除动态快捷",controlIcon("material:RemoveCircle")) { uiTask { shortcuts.removeDynamic(rule.id); dynamicIds = dynamicIds - rule.id; vm.postNotice("已移除动态快捷") } }
            } else {
                list += menuItem("创建动态快捷",controlIcon("material:AddCircle")) { uiTask { shortcuts.addDynamic(rule); dynamicIds = dynamicIds + rule.id; vm.postNotice("已创建动态快捷") } }
            }
        } else list += menuItem("执行动作",controlIcon("material:PlayArrow")) { launchRuleExecution(rule, actionsOnly = true) }
        val common = mutableListOf(
            menuItem("创建副本",controlIcon("material:ContentCopy")) { vm.work { vm.repo.save(vm.repo.getRule(rule.id).duplicate()); vm.postNotice("已创建副本") } },
            menuItem("分享",controlIcon("material:Share")) { uiTask { listOf(vm.repo.getRule(rule.id)).let { ShareActions.share(context,it,components=vm.repo.componentDependencies(it)) } } },
            menuItem("移动到集合",controlIcon("material:DriveFolderUpload")) { movingIds = setOf(rule.id) })
        if (rule.group.isNotBlank()) {
            common += menuItem("移出集合",controlIcon("material:RemoveCircle")) { vm.work { vm.repo.editRule(rule.id) { it.copy(group = "") }; vm.postNotice("已移出集合") } }
        }
        common += menuItem("指令记录",controlIcon("material:History")) { open(Route.Logs(rule.id)) }
        if(!command) common += menuItem("另存为一键指令",controlIcon("material:SaveAs")) { vm.work { vm.repo.save(vm.repo.getRule(rule.id).duplicate(asCommand = true).copy(group = "")); vm.postNotice("已另存为一键指令，可在一键指令页查看") } }
        return listOf(DropdownEntry(list),DropdownEntry(common),DropdownEntry(listOf(menuItem("删除",controlIcon("material:Delete")) {
            val label = rule.name.ifBlank { "未命名指令" }
            pendingDeleteRuleIds = pendingDeleteRuleIds + rule.id
            selected = selected.filterNot { it == rule.id }
            if (undo != null) {
                undo.showUndo(
                    message = "已删除「$label」",
                    onUndo = { pendingDeleteRuleIds = pendingDeleteRuleIds - rule.id },
                    onCommit = {
                        vm.work {
                            try {
                                vm.repo.deleteRules(setOf(rule.id))
                            } finally {
                                withContext(Dispatchers.Main) { pendingDeleteRuleIds = pendingDeleteRuleIds - rule.id }
                            }
                        }
                    },
                )
            } else {
                vm.work {
                    try {
                        vm.repo.deleteRules(setOf(rule.id))
                    } finally {
                        withContext(Dispatchers.Main) { pendingDeleteRuleIds = pendingDeleteRuleIds - rule.id }
                    }
                }
            }
        })))
    }
    val fabVisible = connection == StoreConnectionState.CONNECTED && !searchVisible && selected.isEmpty()
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().then(if(active && fabVisible && LocalAppearance.current.samplesBackdrop) source?.captureModifier ?: Modifier else Modifier)) {
        SearchPage(if(selected.isNotEmpty()) "已选择 ${selected.size} 项" else if(prefs.group !in listOf("全部","置顶")) prefs.group else if(command) "一键指令" else "自动指令",
            query,{ query = it },
            back = if (selected.isEmpty() && prefs.group !in listOf("全部", "置顶")) { { vm.repo.setLayout(command, prefs.copy(group = "全部")) } } else null,
            showEmptyQuery = true,showSearchAction = selected.isEmpty(),
            searchScrollOffset = { if (searchGrid.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchGrid.firstVisibleItemScrollOffset.toFloat() },onSearchVisibility = { searchVisible = it; if(it) addOpen = false }, actions = {
                if(selected.isNotEmpty()) {
                    val selectedInGroup = prefs.group !in listOf("全部", "置顶") || selected.any { id -> homeRules.firstOrNull { it.id == id }?.group?.isNotBlank() == true }
                    TopBarIconButton(onClick = { uiTask { selected = if(selected.size.toLong()==total) emptyList() else vm.repo.queryAllIds(querySpec) } }, icon = AppSymbols.SelectAll, contentDescription = "全选")
                    HukoriIconDropdownMenu(maxHeight=commandMenuMaxHeight(),entries = listOf(
                        DropdownEntry(buildList {
                            add(menuItem("置顶", AppSymbols.Pin) { val ids = selected.toSet(); vm.work { vm.repo.editRules(ids) { it.copy(pinned = true) }; vm.postNotice("已置顶 ${ids.size} 条指令") }; selected = emptyList() })
                            add(menuItem("取消置顶", AppSymbols.Unpin) { val ids = selected.toSet(); vm.work { vm.repo.editRules(ids) { it.copy(pinned = false) }; vm.postNotice("已取消置顶 ${ids.size} 条指令") }; selected = emptyList() })
                            if (!command) {
                                add(menuItem("启用所选", AppSymbols.Ok) { val ids = selected.toSet(); vm.work { vm.repo.editRules(ids) { it.copy(enabled = true) }; vm.postNotice("已启用 ${ids.size} 条指令") }; selected = emptyList() })
                                add(menuItem("停用所选", AppSymbols.Pause) { val ids = selected.toSet(); vm.work { vm.repo.editRules(ids) { it.copy(enabled = false) }; vm.postNotice("已停用 ${ids.size} 条指令") }; selected = emptyList() })
                            }
                        }),
                        DropdownEntry(buildList {
                            add(menuItem("移动到集合", AppSymbols.Folder) { movingIds = selected.toSet() })
                            if (selectedInGroup) {
                                add(menuItem("移出集合", AppSymbols.Remove) { val ids = selected.toSet(); vm.work { vm.repo.editRules(ids) { it.copy(group = "") }; vm.postNotice("已将 ${ids.size} 条指令移出集合") }; selected = emptyList() })
                            }
                            add(menuItem("分享", AppSymbols.Share) { uiTask { selected.map(vm.repo::getRule).let { ShareActions.share(context,it,components=vm.repo.componentDependencies(it)) } } })
                        }),
                        DropdownEntry(listOf(
                            menuItem("删除", AppSymbols.Delete) { deleteIds = selected.toSet() }
                        )),
                    ),collapseOnSelection = true,topBarButton = true) { Icon(AppSymbols.More,"批量操作",Modifier.size(28.dp),tint = MiuixTheme.colorScheme.onSurface) }
                    TopBarIconButton(onClick = { selected = emptyList() }, icon = AppSymbols.Close, contentDescription = "取消选择")
                } else {
                    val sortOptions = listOfNotNull(
                        COMMAND_SORT_NAME to "按名称",
                        COMMAND_SORT_CREATED to "按创建时间",
                        COMMAND_SORT_UPDATED to "按更新时间",
                        if (!command) COMMAND_SORT_ENABLED to "按启用状态" else null,
                    )
                    val columnOptions = listOf(0 to "自动", 1 to "单列", 2 to "双列", 3 to "三列", 4 to "四列")
                    val moreEntries = remember(command, prefs, canonicalSort) {
                        listOf(
                            DropdownEntry(
                                listOf(
                                    com.hewei.hukori.ui.design.hukoriMenuItem(
                                        text = "排序方式",
                                        icon = AppSymbols.Sort,
                                        summary = sortOptions.firstOrNull { it.first == canonicalSort }?.second,
                                        children = sortOptions.map { (id, label) ->
                                            DropdownItem(
                                                text = label,
                                                selected = canonicalSort == id,
                                                onClick = { vm.repo.setLayout(command, prefs.copy(sort = id)) },
                                            )
                                        },
                                    ),
                                    com.hewei.hukori.ui.design.hukoriMenuItem(
                                        text = "倒序排列",
                                        icon = AppSymbols.Replace,
                                        selected = prefs.reverse,
                                        onClick = { vm.repo.setLayout(command, prefs.copy(reverse = !prefs.reverse)) },
                                    ),
                                    com.hewei.hukori.ui.design.hukoriMenuItem(
                                        text = "列数布局",
                                        icon = AppSymbols.GridView,
                                        summary = columnOptions.firstOrNull { it.first == prefs.columns }?.second,
                                        children = columnOptions.map { (count, label) ->
                                            DropdownItem(
                                                text = label,
                                                selected = prefs.columns == count,
                                                onClick = { vm.repo.setLayout(command, prefs.copy(columns = count)) },
                                            )
                                        },
                                    ),
                                ),
                            ),
                            DropdownEntry(
                                buildList {
                                    if (!command) {
                                        add(
                                            com.hewei.hukori.ui.design.hukoriMenuItem(
                                                text = "仅显示已启用",
                                                icon = if (prefs.enabledOnly) AppSymbols.Ok else AppSymbols.Filter,
                                                selected = prefs.enabledOnly,
                                                onClick = { vm.repo.setLayout(false, prefs.copy(enabledOnly = !prefs.enabledOnly)) },
                                            ),
                                        )
                                    }
                                    add(
                                        com.hewei.hukori.ui.design.hukoriMenuItem(
                                            text = "运行记录",
                                            icon = AppSymbols.Log,
                                            onClick = { open(Route.Logs()) },
                                        ),
                                    )
                                },
                            ),
                        )
                    }
                    HukoriIconDropdownMenu(
                        maxHeight = commandMenuMaxHeight(),
                        entries = moreEntries,
                        collapseOnSelection = true,
                        topBarButton = true,
                        modifier = Modifier.testTag("command_more_menu"),
                    ) {
                        Icon(AppSymbols.More, "更多选项", Modifier.size(28.dp), tint = MiuixTheme.colorScheme.onSurface)
                    }
                }
            },extra = {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 6.dp),verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (selected.isNotEmpty()) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (prefs.group == "置顶") AppSymbols.Pin else AppSymbols.Folder, null, Modifier.padding(end = 6.dp).size(16.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                            Text(prefs.group, style = MiuixTheme.textStyles.body2, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                        }
                    } else {
                        val groupMenuEntries = remember(command, prefs, groups) {
                            listOf(DropdownEntry(
                                (listOf("全部","置顶")+groups.map { it.name }).map { name -> menuItem(name,if(name=="置顶") AppSymbols.Pin else AppSymbols.Folder,selected = prefs.group == name) { vm.repo.setLayout(command,prefs.copy(group = name)) } }
                            ))
                        }
                        HukoriIconDropdownMenu(maxHeight=commandMenuMaxHeight(),entries = groupMenuEntries,collapseOnSelection = true,renderInRootScaffold = true,horizontalAlignment = Alignment.Start) {
                            Row(Modifier.padding(horizontal = 10.dp),verticalAlignment = Alignment.CenterVertically) { Text(prefs.group,style = MiuixTheme.textStyles.body2); Icon(AppSymbols.ChevronForward,null,Modifier.padding(start = 6.dp).size(16.dp).graphicsLayer { rotationZ = 90f }) }
                        }
                    }
                    if (!command && prefs.enabledOnly && selected.isEmpty()) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(MiuixTheme.colorScheme.primaryContainer)
                                .clickable { vm.repo.setLayout(false, prefs.copy(enabledOnly = false)) }
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                                .testTag("enabled_only_chip"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("仅已启用", style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.Medium, color = MiuixTheme.colorScheme.onPrimaryContainer)
                            Icon(AppSymbols.Close, "关闭仅显示已启用筛选", Modifier.size(14.dp), tint = MiuixTheme.colorScheme.onPrimaryContainer)
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    val groupedTotal = remember(counts, groups, pendingDeleteCollectionIds) {
                        groups.filterNot { it.id in pendingDeleteCollectionIds }.sumOf { counts[it.name] ?: 0L }
                    }
                    val visibleGroupCount = remember(groups, pendingDeleteCollectionIds) {
                        groups.count { it.id !in pendingDeleteCollectionIds }
                    }
                    val showDisconnected = connection != StoreConnectionState.CONNECTED && connection != StoreConnectionState.CONNECTING
                    if (showDisconnected) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(MiuixTheme.colorScheme.errorContainer.copy(alpha = 0.7f))
                                .clickable { open(Route.Hook) }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("未连接 / 只读", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onErrorContainer)
                            Icon(AppSymbols.ChevronForward, null, Modifier.size(12.dp), tint = MiuixTheme.colorScheme.onErrorContainer)
                        }
                    } else {
                        val countLabel = when {
                            listError.isNotEmpty() -> "数量暂不可用"
                            loading && homeRules.isEmpty() && memory.seededSignature == null -> ""
                            prefs.group == "全部" && visibleGroupCount > 0 -> "共 ${homeTotal + groupedTotal} 条 / $visibleGroupCount 个集合"
                            homeRules.isNotEmpty() || connection == StoreConnectionState.CONNECTED -> "$homeTotal 条指令"
                            else -> ""
                        }
                        MetaText(countLabel, modifier = Modifier.padding(end = 8.dp))
                    }
                }
            }) { padding,searching ->
            val rawSorted = if (!searching || query.isBlank()) homeRules else if (loadedQuery != querySpec) emptyList() else rules
            val sorted = remember(rawSorted, pendingDeleteRuleIds) {
                if (pendingDeleteRuleIds.isEmpty()) rawSorted else rawSorted.filterNot { it.id in pendingDeleteRuleIds }
            }
            val visibleGroups = remember(groups, pendingDeleteCollectionIds) {
                if (pendingDeleteCollectionIds.isEmpty()) groups else groups.filterNot { it.id in pendingDeleteCollectionIds }
            }
            val pageCursor = if (searching && query.isNotBlank()) cursor else homeCursor
            val showCollections = !searching && prefs.group == "全部" && selected.isEmpty()
            val browsePadding = remember(padding, bottom) {
                object : PaddingValues {
                    override fun calculateLeftPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) =
                        padding.calculateLeftPadding(layoutDirection) + 12.dp
                    override fun calculateRightPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) =
                        padding.calculateRightPadding(layoutDirection) + 12.dp
                    override fun calculateTopPadding() = padding.calculateTopPadding() + 8.dp
                    override fun calculateBottomPadding() = padding.calculateBottomPadding() + bottom + 78.dp
                }
            }
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val fontScale = LocalDensity.current.fontScale
                val requested = if(prefs.columns == 0) ((maxWidth-24.dp)/164.dp).toInt().coerceIn(1,4) else prefs.columns
                val minimum = if(fontScale > 1.2f) 150.dp else if(requested >= 3) 100.dp else 152.dp
                val columns = requested.coerceAtMost(((maxWidth-14.dp)/(minimum+10.dp)).toInt().coerceAtLeast(1))
                LazyVerticalStaggeredGrid(columns = StaggeredGridCells.Fixed(columns),state = if(searching) searchGrid else grid,
                    modifier = Modifier.fillMaxSize().semantics { contentDescription = "$columns 列指令列表" },
                    contentPadding = if (searching) searchResultPadding(padding, bottom + 66.dp, top = 8.dp) else browsePadding,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),verticalItemSpacing = 10.dp) {
                    val showDisconnectedBanner = connection != StoreConnectionState.CONNECTED && connection != StoreConnectionState.CONNECTING
                    if (!searching && (showDisconnectedBanner || runtimeState.errors.isNotEmpty())) {
                        item(key = "connection_guidance", span = StaggeredGridItemSpan.FullLine) {
                            val isError = connection != StoreConnectionState.CONNECTED || runtimeState.errors.isNotEmpty()
                            val bannerTitle = when {
                                connection == StoreConnectionState.INCOMPATIBLE -> "系统后端版本不匹配"
                                connection != StoreConnectionState.CONNECTED -> "系统存储未连接（当前只读）"
                                else -> "运行时存在 ${runtimeState.errors.size} 项异常"
                            }
                            val bannerSummary = when {
                                connection == StoreConnectionState.INCOMPATIBLE -> "请更新应弦并重启系统框架模块后再新建或修改指令。"
                                connection != StoreConnectionState.CONNECTED -> "请在 Xposed / LSPosed 中启用「应弦」并勾选「系统框架」作用域后重启设备。"
                                else -> runtimeState.errors.entries.firstOrNull()?.let { "${it.key}：${it.value}" } ?: "点击前往 Hook 管理查看诊断详情。"
                            }
                            Card(
                                modifier = Modifier.fillMaxWidth().testTag("home_status_banner"),
                                colors = CardDefaults.defaultColors(color = if (isError) MiuixTheme.colorScheme.errorContainer else MiuixTheme.colorScheme.surfaceContainer),
                                insideMargin = PaddingValues(14.dp),
                                pressFeedbackType = PressFeedbackType.Sink,
                                onClick = { open(Route.Hook) },
                            ) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Icon(AppSymbols.Info, null, Modifier.size(22.dp), tint = MiuixTheme.colorScheme.error)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(bannerTitle, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.SemiBold, color = MiuixTheme.colorScheme.onErrorContainer)
                                        Text(bannerSummary, style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        Text("前往 Hook 状态 / 查看指南", style = MiuixTheme.textStyles.footnote1, fontWeight = FontWeight.SemiBold, color = MiuixTheme.colorScheme.error)
                                    }
                                    Icon(AppSymbols.ChevronForward, null, Modifier.size(18.dp), tint = MiuixTheme.colorScheme.onErrorContainer)
                                }
                            }
                        }
                    }
                    if(showCollections) items(visibleGroups,key = { "collection:${it.id}" },contentType = { "collection" }) { group ->
                        Card(Modifier.fillMaxWidth().animateItem(),onClick = { vm.repo.setLayout(command,prefs.copy(group = group.name)) },pressFeedbackType = PressFeedbackType.Sink,
                            insideMargin = PaddingValues(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(AppSymbols.FolderFill,null,Modifier.size(30.dp),tint = ruleColor(group.color)); Spacer(Modifier.weight(1f))
                                HukoriIconDropdownMenu(maxHeight=commandMenuMaxHeight(),entries = listOf(DropdownEntry(listOf(
                                    menuItem("编辑集合",AppSymbols.Edit) { editCollection = group },
                                    menuItem("分享集合",AppSymbols.Share) { uiTask { vm.repo.allCards(if(command)1 else 2,group.name).map { vm.repo.getRule(it.id) }.let { ShareActions.share(context,it,listOf(group),vm.repo.componentDependencies(it)) } } },
                                    menuItem("删除集合",AppSymbols.Delete) {
                                        pendingDeleteCollectionIds = pendingDeleteCollectionIds + group.id
                                        if (undo != null) {
                                            undo.showUndo(
                                                message = "已删除集合「${group.name}」（其中的指令不会删除）",
                                                onUndo = { pendingDeleteCollectionIds = pendingDeleteCollectionIds - group.id },
                                                onCommit = {
                                                    vm.work {
                                                        try {
                                                            vm.repo.deleteCollection(group.id)
                                                        } finally {
                                                            withContext(Dispatchers.Main) { pendingDeleteCollectionIds = pendingDeleteCollectionIds - group.id }
                                                        }
                                                    }
                                                },
                                            )
                                        } else {
                                            vm.work {
                                                try {
                                                    vm.repo.deleteCollection(group.id)
                                                } finally {
                                                    withContext(Dispatchers.Main) { pendingDeleteCollectionIds = pendingDeleteCollectionIds - group.id }
                                                }
                                            }
                                        }
                                    }
                                ))),collapseOnSelection = true) { Icon(AppSymbols.More,"集合菜单",Modifier.size(24.dp)) }
                            }
                            Text(group.name,Modifier.padding(top = 8.dp),style = MiuixTheme.textStyles.headline2,fontWeight = FontWeight.Medium,maxLines = 2,overflow = TextOverflow.Ellipsis)
                            if (group.description.isNotBlank()) {
                                MetaText(group.description, modifier = Modifier.padding(top = 4.dp))
                            }
                            MetaText("${counts[group.name] ?: 0} 条指令",modifier = Modifier.padding(top = 6.dp))
                        }
                    }
                    items(sorted,key = { it.id },contentType = { "command" }) { rule ->
                        CommandTile(rule,columns,rule.id==highlightedId,rule.id in selected,selected.isNotEmpty(),if(active) runs[rule.id] else null,
                            Modifier.animateItem(fadeInSpec = tween(160),fadeOutSpec = tween(120),placementSpec = folmeSpring(damping = 1f,response = .3f)),
                            entries = { entries(rule) },open = {
                                if(selected.isEmpty()) open(Route.Editor(rule.id,command))
                                else selected = if(rule.id in selected) selected-rule.id else selected+rule.id
                            },select = { selected = if(rule.id in selected) selected-rule.id else selected+rule.id },
                            execute = { if(command) launchRuleExecution(rule, actionsOnly = false) },
                            onToggleEnabled = { targetEnabled -> vm.work { vm.repo.editRule(rule.id) { it.copy(enabled = targetEnabled) } } })
                    }
                    if(listError.isNotEmpty()) item(span = StaggeredGridItemSpan.FullLine) { HintText(listError,true) }
                    if(!pageCursor.isEmpty && searching == searchVisible && (!searching || loadedQuery == querySpec)) item(key="load-more",span = StaggeredGridItemSpan.FullLine) {
                        LaunchedEffect(active,pageCursor,loading,searchVisible) { if(active && !loading)loadMore() }
                        LoadingPlaceholder()
                    }
                    if (searching && query.isNotBlank() && otherKindTotal > 0L) {
                        val otherTabName = if (command) "自动指令" else "一键指令"
                        item(key = "cross_tab_search_banner", span = StaggeredGridItemSpan.FullLine) {
                            Card(
                                modifier = Modifier.fillMaxWidth().padding(top = if (sorted.isNotEmpty()) 6.dp else 0.dp),
                                insideMargin = PaddingValues(14.dp),
                                pressFeedbackType = PressFeedbackType.Sink,
                                onClick = { onSwitchTab(if (command) 1 else 0) },
                            ) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    Icon(if (command) AppSymbols.ControlCenter else controlIcon("material:Bolt"), null, Modifier.size(22.dp), tint = MiuixTheme.colorScheme.primary)
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text("在「$otherTabName」中找到 $otherKindTotal 条匹配", style = MiuixTheme.textStyles.body2, fontWeight = FontWeight.Medium)
                                        MetaText("点击下方条目直接编辑，或点此切换至$otherTabName")
                                    }
                                    Icon(AppSymbols.ChevronForward, null, Modifier.size(18.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                                }
                            }
                        }
                        items(otherKindRules, key = { "other:${it.id}" }, contentType = { "other_command" }) { rule ->
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                insideMargin = PaddingValues(12.dp),
                                pressFeedbackType = PressFeedbackType.Sink,
                                onClick = { open(Route.Editor(rule.id, !command)) },
                            ) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    val accent = ruleColor(rule.color)
                                    if (isRuleBitmapIcon(rule.icon)) {
                                        RuleIconGlyph(rule.icon, tint = accent, size = 28.dp)
                                    } else {
                                        Box(Modifier.size(28.dp).background(accent, CircleShape), contentAlignment = Alignment.Center) {
                                            Icon(ruleIcon(rule.icon), null, Modifier.size(16.dp), tint = if (accent.luminance() > .6f) Color.Black else Color.White)
                                        }
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(rule.name, style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (rule.description.isNotBlank()) MetaText(rule.description)
                                    }
                                    MetaText(otherTabName)
                                }
                            }
                        }
                    }
                    if(connection==StoreConnectionState.CONNECTED && listError.isEmpty() && !loading && sorted.isEmpty() && (!searching || (query.isNotBlank() && otherKindTotal == 0L)) && (!showCollections || visibleGroups.isEmpty())) item(span = StaggeredGridItemSpan.FullLine) {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            when {
                                searching -> EmptyState("没有找到指令", "试试其他标题、描述或切换至${if (command) "自动指令" else "一键指令"}", AppSymbols.Search)
                                !command && prefs.enabledOnly -> {
                                    EmptyState("暂无已启用的自动指令", "当前已开启「仅显示已启用」筛选，关闭筛选可查看全部指令", AppSymbols.Filter)
                                    Button(
                                        onClick = { vm.repo.setLayout(false, prefs.copy(enabledOnly = false)) },
                                        colors = ButtonDefaults.buttonColorsPrimary(),
                                    ) { Text("显示全部", color = MiuixTheme.colorScheme.onPrimary) }
                                }
                                prefs.group == "置顶" -> EmptyState("暂无置顶指令", "在指令卡片右侧菜单中选择「置顶」，即可快速访问", AppSymbols.Pin)
                                prefs.group !in listOf("全部", "置顶") -> {
                                    EmptyState("「${prefs.group}」集合暂无指令", "新建指令将自动归入此集合，也可从其他分组移入", AppSymbols.Folder)
                                    Button(
                                        onClick = ::createRuleInCurrentGroup,
                                        colors = ButtonDefaults.buttonColorsPrimary(),
                                    ) { Text("新建指令", color = MiuixTheme.colorScheme.onPrimary) }
                                }
                                command -> {
                                    EmptyState("还没有一键指令", "一键指令用于手动点击或桌面快捷方式即时触发一连串操作", controlIcon("material:Bolt"))
                                    Button(
                                        onClick = {
                                            vm.work {
                                                vm.repo.save(Samples.command().duplicate(asCommand = true))
                                                vm.postNotice("已添加示例一键指令")
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColorsPrimary(),
                                    ) { Text("添加示例指令", color = MiuixTheme.colorScheme.onPrimary) }
                                }
                                else -> {
                                    EmptyState("还没有自动指令", "自动指令由系统事件、应用切换或定时条件自动触发运行", AppSymbols.ControlCenter)
                                    Button(
                                        onClick = {
                                            vm.work {
                                                vm.repo.save(Samples.screen().duplicate())
                                                vm.postNotice("已添加示例自动指令（默认停用）")
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColorsPrimary(),
                                    ) { Text("添加示例指令", color = MiuixTheme.colorScheme.onPrimary) }
                                }
                            }
                        }
                    }
                }
            }
        }
        }
        if(connection==StoreConnectionState.CONNECTED && !searchVisible && selected.isEmpty()) AddCommandMenu(addOpen,{ addOpen = !addOpen },source,Modifier.align(Alignment.BottomEnd).padding(end = 20.dp,bottom = bottom+12.dp),
            create = { addOpen = false; createRuleInCurrentGroup() },collection = { addOpen = false; editCollection = CommandCollection(name = "",command = command) },
            url = { addOpen = false; importText = "" },clipboard = {
                import {
                    val text = context.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                    check(text.isNotBlank()) { "剪贴板没有文本" }
                    if(text.trim().startsWith("https://")) ShareActions.download(context,text) else CommandTransfer.parse(text)
                }
            },file = { addOpen = false; pickFile.launch(arrayOf("application/json","text/plain","application/octet-stream")) })
        val deletingIds = deleteIds.orEmpty()
        ConfirmDialog(deleteIds != null,"删除指令","将删除所选的 ${deleteIds?.size ?: 0} 条指令。",{ deleteIds = null }) {
            val ids = deletingIds; vm.work { vm.repo.deleteRules(ids); withContext(Dispatchers.Main) { selected = selected.filterNot { it in ids }; deleteIds = null } }
        }
        RetainedPopup(movingIds) { ids, show, finished ->
            val action = rememberPopupAction(show)
            val choices = rememberPopupSnapshot(show, groups)
            FormOverlayDialog(scrollHeader=true, show = show, title = "移动到集合", onDismissRequest = { action.execute { movingIds = null } },
                onDismissFinished = { action.finish(); finished() }) {
                FormDialogBody(actions={TextButton("取消", { action.execute { movingIds = null } }, Modifier.fillMaxWidth())}) {
                    if (choices.isEmpty()) HintText("暂无集合，可直接点击下方新建集合")
                    Column {
                        choices.forEach { group -> BasicComponent(title = group.name, summary = group.description.ifBlank { null }, modifier = Modifier.formPreferenceInteraction(), onClick = {
                            if (action.execute { vm.work { vm.repo.editRules(ids) { it.copy(group = group.name) }; vm.postNotice("已移动到「${group.name}」") }; selected = emptyList() }) movingIds = null
                        }, startAction = { Icon(AppSymbols.FolderFill, null, Modifier.padding(end = 12.dp).size(22.dp), tint = ruleColor(group.color)) }) }
                        BasicComponent(
                            title = "新建集合",
                            modifier = Modifier.formPreferenceInteraction(),
                            onClick = {
                                if (action.execute {
                                        pendingMoveAfterCreateIds = ids
                                        editCollection = CommandCollection(name = "", command = command)
                                    }) movingIds = null
                            },
                            startAction = { Icon(AppSymbols.Add, null, Modifier.padding(end = 12.dp).size(22.dp), tint = MiuixTheme.colorScheme.primary) },
                        )
                    }
                }
            }
        }
        RetainedPopup(editCollection) { group,show,finished -> CollectionDialog(group,{ editCollection = null; pendingMoveAfterCreateIds = null },show,finished) { changed ->
            val pendingMove = pendingMoveAfterCreateIds
            pendingMoveAfterCreateIds = null
            vm.work {
                vm.repo.saveCollection(changed)
                if (!pendingMove.isNullOrEmpty()) {
                    vm.repo.editRules(pendingMove) { it.copy(group = changed.name) }
                    withContext(Dispatchers.Main) { selected = emptyList() }
                    vm.postNotice("已创建并移动到「${changed.name}」")
                }
                withContext(Dispatchers.Main) { editCollection = null }
            }
        } }
        RetainedPopup(importText) { initial,show,finished ->
            val action = rememberPopupAction(show)
            var url by rememberSaveable { mutableStateOf(initial) }
            FormOverlayDialog(scrollHeader=true, show = show,title = "从 URL 导入",onDismissRequest = { action.execute { importText = null } },onDismissFinished = { action.finish(); finished() }) {
                FormDialogBody(actions={
                    Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton("取消",{ action.execute { importText = null } },Modifier.weight(1f))
                        TextButton("读取",{ val address = url; if (action.execute { import { ShareActions.download(context,address) } }) importText = null },Modifier.weight(1f),enabled = url.isNotBlank(),colors = ButtonDefaults.textButtonColorsPrimary())
                    }
                }) {
                    EditorField("HTTPS 分享链接",url) { url = it }
                }
            }
        }
        val importShown = importing || preview != null || importError.isNotEmpty()
        var importMounted by remember { mutableStateOf(importShown) }
        if (importShown && !importMounted) importMounted = true
        if (importMounted) {
        val importAction = rememberPopupAction(importShown)
        FormOverlayDialog(scrollHeader=true, show = importShown, title = "导入指令", onDismissRequest = { if (!importing) importAction.execute { preview = null; importError = "" } },
            onDismissFinished = { importAction.finish(); if (!importing && preview == null && importError.isEmpty()) importMounted = false }) {
            // Observe live values in the actual overlay composition. Capturing a completed
            // tuple outside the host can leave the first loading frame retained there.
            val (reading, shownPreview, shownError) = rememberPopupSnapshot(
                importing || preview != null || importError.isNotEmpty(), Triple(importing, preview, importError))
            FormDialogBody(actions={
                shownPreview?.let { ready ->
                TextButton("导入", {
                    if (importAlive && preview===ready && !importing) importAction.execute {
                        val lease=resourceOwner.acquire()
                        importing=true
                        vm.work {
                            try {
                                val materialized = CommandTransfer.materialize(ready)
                                vm.repo.importRules(materialized.rules, materialized.collections, materialized.components, materialized.contextMenus, images=materialized.images, gestures=materialized.gestures)
                                withContext(Dispatchers.Main) { if(importAlive && preview===ready) { preview=null;importError="" }; vm.postNotice("导入完成") }
                            } catch(cancelled:CancellationException) { throw cancelled }
                            catch(failure:Exception) { withContext(Dispatchers.Main) {
                                if(importAlive && preview===ready) {
                                    importError=failure.message ?: "导入失败，请重试"
                                    importAction.finish()
                                }
                            } }
                            finally { lease.close();withContext(NonCancellable+Dispatchers.Main) { if(importAlive)importing=false } }
                        }.invokeOnCompletion { lease.close() }
                    }
                }, Modifier.fillMaxWidth(), enabled = ready.canImport && !importAction.pending && !importing,
                    colors = ButtonDefaults.textButtonColorsPrimary())
                }
                if (!reading) TextButton("关闭", { importAction.execute { preview = null; importError = "" } }, Modifier.fillMaxWidth())
            }) {
                if (reading) LoadingPlaceholder()
                if (shownError.isNotEmpty()) HintText(shownError, true)
                shownPreview?.let { ready ->
                    Text("${ready.title} / ${ready.rules.size} 条指令")
                    ready.rules.forEach { Text(it.name, style = MiuixTheme.textStyles.body2) }
                    ready.issues.forEach { HintText(it, true) }
                    HukoriReveal(ready.gestures.isNotEmpty(),scene=HukoriDisclosureScene.DependentField) { HintText("携带 ${ready.gestures.size} 个手势；同 ID 同内容复用，冲突内容保留为新 ID，并重映射静态引用。") }
                    HukoriReveal(ready.dynamicGestures.isNotEmpty(),scene=HukoriDisclosureScene.ValidationMessage) { HintText("动态手势依赖需核对，表达式不会被执行或改写：\n"+ready.dynamicGestures.joinToString("\n"),true) }
                    if (ready.canImport) HintText("导入后自动指令保持停用；所有内容保存为新副本。")
                }
            }
        }
        }
        RetainedPopup(displayText) { item,show,finished -> val (title,value) = item; FormOverlayDialog(scrollHeader=true, show = show,title = title,onDismissRequest = { displayText = null },onDismissFinished = finished) {
            FormDialogBody(actions={TextButton("复制",{ context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(title,value)); displayText = null; vm.postNotice("已复制") },Modifier.fillMaxWidth())}) {
                androidx.compose.foundation.text.selection.SelectionContainer { Text(value,style = MiuixTheme.textStyles.body2) }
            }
        } }
    }
}

@Composable private fun CommandTile(rule: RuleDefinition,columns: Int,highlighted: Boolean,selected: Boolean,selectionMode: Boolean,run: ExecutionUiState?,modifier: Modifier,
    entries: ()->List<DropdownEntry>,open: ()->Unit,select: ()->Unit,execute: ()->Unit,onToggleEnabled: (Boolean)->Unit) {
    val accent = ruleColor(rule.color)
    val colors = MiuixTheme.colorScheme
    val compact = columns >= 3
    val background = lerp(colors.surfaceContainer,accent,if(colors.background.luminance()<.5f) .15f else .09f)
    var menuOpen by remember(rule.id) { mutableStateOf(false) }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(rule.id) { onDispose { alive = false } }
    val highlightTarget = if (highlighted || selected) 1f else 0f
    var highlightAnimated by remember(rule.id) { mutableStateOf(highlightTarget > 0f) }
    if (highlightTarget > 0f && !highlightAnimated) highlightAnimated = true
    val highlight = if (highlightAnimated) {
        animateFloatAsState(highlightTarget, tween(250), label = "commandHighlight").value
    } else 0f
    Card(modifier.fillMaxWidth().testTag("command_tile_${rule.id}").then(if(highlight>0f) Modifier.border(2.dp,accent.copy(alpha=highlight),androidx.compose.foundation.shape.RoundedCornerShape(CardDefaults.CornerRadius)) else Modifier),
        colors = CardDefaults.defaultColors(color = background),insideMargin = PaddingValues(if(compact) 10.dp else 14.dp),
        onClick = open,onLongPress = {menuOpen=true},pressFeedbackType = PressFeedbackType.Sink) {
        @Composable fun badge() {
            if(selectionMode) IconButton(onClick = select) { Checkbox(state = androidx.compose.ui.state.ToggleableState(selected),onClick = null) }
            else if (isRuleBitmapIcon(rule.icon)) {
                RuleIconGlyph(rule.icon, tint = accent, size = if (compact) 28.dp else 32.dp)
            } else Box(Modifier.size(if(compact)28.dp else 32.dp).background(accent,CircleShape),contentAlignment=Alignment.Center) {
                Icon(ruleIcon(rule.icon),null,Modifier.size(if(compact)18.dp else 20.dp),tint=if(accent.luminance()>.6f)Color.Black else Color.White)
            }
        }

        @Composable fun moreButton() {
            if (!selectionMode) {
                Box {
                    IconButton(onClick = { menuOpen = true }, modifier = Modifier.testTag("command_menu_${rule.id}")) {
                        Icon(AppSymbols.More, "${rule.name} 菜单", Modifier.size(if (compact) 20.dp else 22.dp), tint = colors.onSurfaceVariantActions)
                    }
                    CommandPopup(menuOpen, { menuOpen = false }, entries, expandAll = true)
                }
            }
        }

        @Composable fun control() {
            if(rule.isCommand) IconButton(onClick = execute,enabled = !selectionMode,
                modifier = Modifier.semantics { contentDescription = if(run == null) "运行 ${rule.name}" else if(run.unknown) "查看运行状态 ${rule.name}" else "停止运行 ${rule.name}" }) {
                var everBusy by remember(rule.id) { mutableStateOf(run != null) }
                if (run != null && !everBusy) everBusy = true
                if (!everBusy) {
                    Icon(controlIcon("material:PlayArrow"), null, Modifier.size(24.dp), tint = accent)
                } else {
                    AnimatedContent(run != null,transitionSpec = { fadeIn(tween(120)) togetherWith fadeOut(tween(100)) },label = "execution") { busy ->
                        if(busy) {
                            if(run?.unknown == true) Icon(AppSymbols.Info,null,Modifier.size(24.dp),tint = accent)
                            else Box(Modifier.size(26.dp), contentAlignment = Alignment.Center) {
                                InfiniteProgressIndicator(color = colors.error, size = 26.dp, strokeWidth = 2.dp)
                                Box(Modifier.size(9.dp).background(colors.error, RoundedCornerShape(2.dp)))
                            }
                        }
                        else Icon(controlIcon("material:PlayArrow"),null,Modifier.size(24.dp),tint = accent)
                    }
                }
            } else Box(
                modifier = Modifier.defaultMinSize(minWidth = 48.dp, minHeight = 48.dp),
                contentAlignment = Alignment.Center,
            ) {
                Switch(
                    checked = rule.enabled,
                    onCheckedChange = { target -> if (alive && active && !selectionMode) onToggleEnabled(target) },
                    enabled = !selectionMode,
                )
            }
        }
        @Composable fun description(modifier: Modifier = Modifier) {
            Column(modifier) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(rule.name,Modifier.weight(1f),style = if(compact) MiuixTheme.textStyles.body2 else MiuixTheme.textStyles.headline2,
                        fontWeight = FontWeight.SemiBold,maxLines = 1,overflow = TextOverflow.Ellipsis)
                    if(rule.pinned) Icon(controlIcon("material:PushPin"),"已置顶",Modifier.padding(start = 4.dp).size(13.dp),tint = accent)
                }
                val summary = rule.description.ifBlank { rule.hook?.let { "当 ${it.methodName}\n执行 ${rule.actions.size} 个动作" } ?: rule.actions.joinToString(" / ") { it.language.displayName() } }
                if(summary.isNotBlank()) Text(summary,Modifier.padding(top = 5.dp),style = MiuixTheme.textStyles.footnote1,
                    color = colors.onSurfaceVariantSummary,maxLines = 2,overflow = TextOverflow.Ellipsis)
                if(run?.unknown == true) MetaText("连接中断 / 点击查看状态",modifier = Modifier.padding(top = 4.dp))
            }
        }
        if (columns == 1) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                badge()
                description(Modifier.weight(1f))
                control()
                moreButton()
            }
        } else if (compact) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                badge()
                Spacer(Modifier.weight(1f))
                moreButton()
            }
            Spacer(Modifier.height(6.dp))
            description()
            if (!selectionMode) {
                Spacer(Modifier.height(4.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    control()
                }
            }
        } else {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                badge()
                Spacer(Modifier.weight(1f))
                control()
                moreButton()
            }
            Spacer(Modifier.height(8.dp))
            description()
        }
    }
}

@Composable private fun CollectionDialog(group: CommandCollection,dismiss: ()->Unit,show: Boolean,onFinished: ()->Unit,save: (CommandCollection)->Unit) {
    var name by rememberSaveable(group.id) { mutableStateOf(group.name) }
    var description by rememberSaveable(group.id) { mutableStateOf(group.description) }
    var color by rememberSaveable(group.id) { mutableStateOf(group.color.ifBlank { "blue" }) }
    val action = rememberPopupAction(show)
    FormOverlayDialog(scrollHeader=true, show = show,title = if(group.name.isEmpty()) "新建集合" else "编辑集合",onDismissRequest = { action.execute(dismiss) },onDismissFinished = { action.finish(); onFinished() }) {
            FormDialogBody(actions={
                Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton("取消",{ action.execute(dismiss) },Modifier.weight(1f)); TextButton("保存",{ val next = group.copy(name = name.trim(), description = description.trim(), color = color); if (action.execute { save(next) }) dismiss() },Modifier.weight(1f),enabled = name.isNotBlank(),colors = ButtonDefaults.textButtonColorsPrimary())
                }
            }) {
                FormFields {
                    EditorField("名称",name) { name = it }
                    EditorField("描述",description,multiline = true) { description = it }
                    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        MetaText("集合颜色")
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            COLLECTION_COLORS.forEach { (key, label) ->
                                val swatch = ruleColor(key)
                                val chosen = color == key
                                Box(
                                    modifier = Modifier
                                        .size(32.dp)
                                        .clip(CircleShape)
                                        .background(swatch)
                                        .then(if (chosen) Modifier.border(2.dp, MiuixTheme.colorScheme.onSurface, CircleShape) else Modifier)
                                        .clickable { color = key }
                                        .semantics { contentDescription = label },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (chosen) {
                                        Icon(AppSymbols.Ok, null, Modifier.size(16.dp), tint = if (swatch.luminance() > 0.6f) Color.Black else Color.White)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
}

@Composable private fun BoxScope.AddCommandMenu(expanded: Boolean,toggle: ()->Unit,source: HukoriBackdrop?,modifier: Modifier,
    create: ()->Unit,collection: ()->Unit,url: ()->Unit,clipboard: ()->Unit,file: ()->Unit) {
    val action = rememberPopupAction(expanded)
    val currentAction by rememberUpdatedState(action)
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val currentExpanded by rememberUpdatedState(expanded)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun choose(callback: () -> Unit) { if (alive && active && currentAction === action) action.execute(callback) }
    fun toggleMenu() { if (alive && active) { if (currentExpanded) action.execute(toggle) else toggle() } }
    var everExpanded by remember { mutableStateOf(expanded) }
    if (expanded && !everExpanded) everExpanded = true
    val fraction = if (everExpanded) {
        animateFloatAsState(if(expanded) 1f else 0f,folmeSpring(damping = 1f,response = .3f),label = "addMenu").value
    } else 0f
    if(fraction > .001f) {
        HukoriMenuBackdrop(source,fraction,Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.windowDimming.copy(alpha = .16f*fraction)).clickable(onClick = ::toggleMenu))
    }
    Column(modifier,horizontalAlignment = Alignment.End,verticalArrangement = Arrangement.spacedBy(10.dp)) {
        AnimatedVisibility(expanded,enter = fadeIn(tween(160))+slideInVertically(folmeSpring(damping=1f,response=.3f)) { it/5 },
            exit = fadeOut(tween(120))+slideOutVertically(tween(180)) { it/6 }) {
            Column(Modifier.hukoriContentInteraction(expanded && active),horizontalAlignment = Alignment.End,verticalArrangement = Arrangement.spacedBy(10.dp)) {
                listOf(Triple("从文件导入",AppSymbols.Import,file),Triple("从剪贴板导入",AppSymbols.Paste,clipboard),
                    Triple("从 URL 导入",AppSymbols.Link,url),Triple("新建集合",AppSymbols.FolderFill,collection)).forEach { (label,icon,click) ->
                    Button(onClick = { choose(click) },cornerRadius = 50.dp,colors = ButtonDefaults.buttonColors(color = MiuixTheme.colorScheme.surfaceContainer),insideMargin = PaddingValues(horizontal = 20.dp,vertical = 14.dp)) {
                        Icon(icon,null,Modifier.size(22.dp)); Spacer(Modifier.width(12.dp)); Text(label)
                    }
                }
                Button(onClick = { choose(create) }, cornerRadius = 50.dp, colors = ButtonDefaults.buttonColorsPrimary(), insideMargin = PaddingValues(horizontal = 22.dp, vertical = 14.dp)) {
                    Icon(AppSymbols.Add, null, Modifier.size(22.dp), tint = MiuixTheme.colorScheme.onPrimary)
                    Spacer(Modifier.width(12.dp))
                    Text("新建", color = MiuixTheme.colorScheme.onPrimary, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        val fabModifier = Modifier.noticeObstruction()
        if (LocalAppearance.current.usesGlass) {
            top.yukonga.miuix.kmp.glass.GlassFloatingActionButton(onClick = ::toggleMenu,
                modifier = fabModifier,
                backdrop = glassBackdrop(source), size = 56.dp,
                stroke = glassStroke(top.yukonga.miuix.kmp.glass.GlassFloatingActionButtonDefaults.stroke())) {
                Icon(AppSymbols.Add, if (expanded) "关闭新增菜单" else "添加指令",
                    Modifier.size(26.dp).graphicsLayer { rotationZ = 45f * fraction })
            }
        } else {
            FloatingActionButton(onClick = ::toggleMenu, modifier = fabModifier, minHeight = 56.dp, minWidth = 56.dp) {
                Icon(AppSymbols.Add, if (expanded) "关闭新增菜单" else "添加指令",
                    Modifier.size(26.dp).graphicsLayer { rotationZ = 45f * fraction }, tint = MiuixTheme.colorScheme.onPrimary)
            }
        }
    }
}
