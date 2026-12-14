package com.hewei.hukori.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import top.yukonga.miuix.kmp.glass.GlassTabRowDefaults
import top.yukonga.miuix.kmp.utils.PagerNavigationSpringSpec
import top.yukonga.miuix.kmp.utils.springAnimateToPage
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun flowBranchLabel(isIf: Boolean, index: Int, branch: FlowBranch): String {
    val role = if (!isIf) "Case ${index + 1}" else if (index == 0) "如果" else if (index == 1) "否则如果" else "否则如果 $index"
    return listOf(role, branch.name, if (branch.enabled) "" else "已停用").filter(String::isNotBlank).joinToString(" / ")
}

@Composable private fun FlowMenu(icon: String, label: String, tag: String, items: List<DropdownItem>) {
    var show by remember { mutableStateOf(false) }
    Box {
        EditorIcon(icon, label, tag = tag, click = { show = true })
        CommandPopup(show, { show = false }, listOf(DropdownEntry(items)))
    }
}

internal data class FlowListRow(val id: String, val node: ScriptNode?, val group: FlowCondition?, val alias: String)
private data class FlowRename(val rowId: String, val name: String, val target: InsertionTarget? = null, val collection: Boolean = false)

@Composable internal fun FlowWorkspace(
    vm: HukoriViewModel, edit: NodeEditSession, node: ScriptNode,
    initialBranch: String, groupId: String, back: () -> Unit, save: () -> Unit, busy: Boolean,
    open: (Route) -> Unit, overlay: @Composable () -> Unit, acceptsInput: () -> Boolean = { true },
    extraActions: (@Composable RowScope.() -> Unit)? = null,
    testBanner: (@Composable () -> Unit)? = null,
    onTestRun: ((RuleDefinition, Boolean) -> Unit)? = null,
) {
    val spec = remember(node) { FlowCapabilities.parse(node) }
    val isIf = FlowCapabilities.providerOf(node) == FlowCapabilities.IF
    val isApplicationSet = FlowCapabilities.providerOf(node) == FlowCapabilities.APPLICATION_SET
    val fallbackTitle = if (isIf) "否则" else "默认分支"
    val branches = spec.branches
    val ids = branches.map { it.id } + listOfNotNull("default".takeIf { spec.fallback != null })
    var selection by rememberSaveable(edit.key, initialBranch) { mutableStateOf(initialBranch) }
    val selected = if (groupId.isNotEmpty()) initialBranch else selection.takeIf { it in ids } ?: ids.firstOrNull().orEmpty()
    val activeGroup = if (groupId.isEmpty()) null else branches.find { it.id == selected }?.let { FlowEditorLists.findGroup(it, groupId) }
    val observed = edit.child.working.collectAsState()
    val scope = rememberCoroutineScope()
    val tabs = rememberSaveableStateHolder()
    val tabList = rememberLazyListState()
    var opening by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf<FlowRename?>(null) }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current && !busy)
    val permitted by rememberUpdatedState(acceptsInput)
    var alive by remember(edit) { mutableStateOf(true) }
    DisposableEffect(edit) { onDispose { alive = false } }
    fun canEdit() = alive && active && permitted() && !edit.closed
    val draft = remember(edit) { RuleDraft(edit.child, observed, ::canEdit) }


    val undo = LocalHukoriUndo.current
    fun change(transform: (ScriptNode) -> ScriptNode): Boolean {
        if (!canEdit()) return false
        return runCatching { edit.child.transform { rule -> rule.updateNode(CapabilityKind.ACTION, node.id) { current ->
            current.copy(node = transform(requireNotNull(current.node)))
        } } }.onFailure { vm.postNotice(it.message ?: "分支已改变") }.isSuccess
    }
    fun removeWithTargetedUndo(
        label: String,
        onRestore: () -> Unit = {},
        remove: (ScriptNode) -> Pair<ScriptNode, (ScriptNode) -> ScriptNode>?,
    ): Boolean {
        if (!canEdit()) return false
        var restoreFn: ((ScriptNode) -> ScriptNode)? = null
        val ok = change { owner ->
            val result = remove(owner) ?: return@change owner
            restoreFn = result.second
            result.first
        }
        val restore = restoreFn
        if (ok && restore != null) {
            undo?.showUndo("已删除「$label」", onUndo = {
                if (!edit.closed) {
                    runCatching {
                        edit.child.transform { rule ->
                            rule.updateNode(CapabilityKind.ACTION, node.id) { current ->
                                current.copy(node = restore(requireNotNull(current.node)))
                            }
                        }
                    }
                    onRestore()
                }
            })
        }
        return ok && restore != null
    }
    fun setSpec(transform: (FlowSpec) -> FlowSpec) = change { owner -> FlowCapabilities.withSpec(owner, transform(FlowCapabilities.parse(owner))) }
    fun setBranch(id: String, transform: (FlowBranch) -> FlowBranch) = setSpec { current ->
        require(current.branches.any { it.id == id }) { "分支已移除" }
        current.copy(branches = current.branches.map { if (it.id == id) transform(it) else it })
    }
    fun openCollection(address: String, itemId: String = "", order: Boolean = false, prepare: (ScriptNode) -> ScriptNode = { it }) {
        if (opening || !canEdit()) return
        opening = true
        scope.launch {
            try {
                openCollectionDraft(vm, edit.key, edit.editorValue, address, { canEdit() }, prepare = { child ->
                    val value = child.value
                    val original = requireNotNull(value.node)
                    val next = prepare(original)
                    if (next != original) child.update(value.copy(node = next))
                }) { child -> open(Route.NodeCollection(child.key, address, itemId, order)) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { vm.postNotice(failure.message ?: "无法打开草稿") }
            finally { opening = false }
        }
    }
    fun addGroup(target: InsertionTarget, address: String) {
        val newGroup = FlowCondition()
        openCollection(address, newGroup.id) { owner ->
            val (base, path) = FlowEditorLists.collection(owner, target)
            val rows = EditorCollections.entries(base, path)
            EditorCollections.set(base, path, rows.map { it.value } + Wire.json.encodeToJsonElement(newGroup).jsonObject)
        }
    }
    fun renameEntry(target: InsertionTarget, id: String, old: String) { rename = FlowRename(id, old, target) }
    fun renameSection(address: String) = menuItem("重命名分组", controlIcon("material:Edit")) {
        rename = FlowRename(address, node.editor.collections[address].orEmpty(), collection = true)
    }
    fun sectionTitle(address: String, type: String) = node.editor.collections[address]?.takeIf(String::isNotBlank)?.let { "$it / $type" } ?: type
    fun updateGroup(branchId: String, group: FlowEditorLists.Group, transform: (FlowCondition) -> FlowCondition) = setBranch(branchId) { branch ->
        fun replace(current: FlowCondition): FlowCondition = if (current.id == group.value.id) transform(current)
            else current.copy(children = current.children.map(::replace))
        branch.copy(condition = replace(branch.condition))
    }

    val titles = if (isApplicationSet) listOf("每个应用") else branches.mapIndexed { index, branch -> flowBranchLabel(isIf, index, branch) } + listOfNotNull(fallbackTitle.takeIf { spec.fallback != null })
    val title = if (activeGroup == null) FlowCapabilities.title(node.provider) else activeGroup.value.editor.name.ifBlank { "条件组" }
    val groupBreadcrumbs = remember(branches, selected, groupId, isIf) {
        if (groupId.isEmpty()) emptyList()
        else {
            val branchIdx = branches.indexOfFirst { it.id == selected }
            val branch = branches.getOrNull(branchIdx)
            if (branch == null) emptyList()
            else {
                val rootLabel = flowBranchLabel(isIf, branchIdx, branch)
                fun trace(current: FlowCondition, acc: List<String>): List<String>? {
                    if (current.id == groupId) return acc
                    return current.children.firstNotNullOfOrNull { child ->
                        trace(child, acc + child.editor.name.ifBlank { "条件组" })
                    }
                }
                trace(branch.condition, listOf(FlowCapabilities.title(node.provider), rootLabel)) ?: listOf(rootLabel, "条件组")
            }
        }
    }
    LaunchedEffect(selected, ids) {
        val idx = ids.indexOf(selected)
        if (idx >= 0) runCatching { tabList.animateScrollToItem(idx) }
    }
    val tabBar: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!isIf && !isApplicationSet && groupId.isEmpty()) {
                FormPreferences(Modifier.fillMaxWidth().testTag("flow_switch_global_bar")) {
                    CapabilityChoice("匹配方式", if (spec.mode == FlowMode.CONDITIONS) "按条件" else "按值",
                        listOf("按条件", "按值"), enabled = active && !opening) { selected ->
                        setSpec { it.copy(mode = if (selected == "按条件") FlowMode.CONDITIONS else FlowMode.VALUE) }
                    }
                    CapabilityChoice("命中方式", if (spec.policy == FlowPolicy.FIRST) "首个命中" else "多个命中",
                        listOf("首个命中", "多个命中"), enabled = active && !opening) { selected ->
                        setSpec { it.copy(policy = if (selected == "首个命中") FlowPolicy.FIRST else FlowPolicy.ALL) }
                    }
                }
            }
            if (groupId.isEmpty()) Row(Modifier.fillMaxWidth().testTag("flow_tabs"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (ids.isNotEmpty()) {
                    val tabColors = GlassTabRowDefaults.primaryColors()
                    LazyRow(
                        state = tabList,
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        itemsIndexed(titles, key = { index, _ -> ids.getOrElse(index) { index.toString() } }) { index, tabTitle ->
                            val chosen = ids.getOrNull(index) == selected
                            val bg by animateColorAsState(if (chosen) tabColors.selectedContainerColor else MiuixTheme.colorScheme.surfaceContainerHigh, label = "flowTabBg")
                            val fg by animateColorAsState(if (chosen) tabColors.selectedContentColor else tabColors.contentColor, label = "flowTabFg")
                            Box(
                                Modifier
                                    .heightIn(min = 40.dp)
                                    .clip(CircleShape)
                                    .background(bg)
                                    .clickable(enabled = active && !opening) { selection = ids[index] }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = tabTitle,
                                    style = if (chosen) MiuixTheme.textStyles.subtitle else MiuixTheme.textStyles.body2,
                                    color = fg,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
                if (!isApplicationSet) FlowMenu("Add", "添加分支", "flow_add_branch", listOf(
                    menuItem(if (isIf) "添加否则如果" else "添加 Case", controlIcon("material:Add"), branches.size < 64) {
                        val next = FlowBranch()
                        if (setSpec { require(it.branches.size < 64); it.copy(branches = it.branches + next) }) selection = next.id
                    }, menuItem("添加$fallbackTitle", controlIcon("material:AccountTree"), spec.fallback == null) {
                        if (setSpec { it.copy(fallback = it.fallback ?: FlowBlock()) }) selection = "default"
                    }))
            }
            if (groupBreadcrumbs.size > 1) {
                Text(
                    text = groupBreadcrumbs.joinToString(" / "),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp).testTag("flow_group_breadcrumbs"),
                )
            }
        }
    }
    HukoriPage(title, back, fixedTitle = true, bottom = tabBar, actions = {
        extraActions?.invoke(this)
        EditorIcon("Check", "保存", enabled = !busy && !opening, tag = if (groupId.isEmpty()) "node_config_save" else "collection_item_save") {
            if (groupId.isEmpty()) FlowEditorLists.invalidBranch(node)?.let { selection = it }
            save()
        }
    }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal))
            .imePadding().testTag("flow_overview")) {
            val side = ((maxWidth - 800.dp) / 2).coerceAtLeast(12.dp)
            val pageIds = if (groupId.isEmpty()) ids else listOf(selected)
            val pager = rememberPagerState(initialPage = pageIds.indexOf(selected).coerceAtLeast(0)) { pageIds.size }
            var requested by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(selected, pageIds) {
                val target = pageIds.indexOf(selected)
                if (target >= 0 && (pager.currentPage != target || pager.currentPageOffsetFraction != 0f)) {
                    requested = selected
                    try { pager.springAnimateToPage(target) } finally { requested = null }
                }
            }
            LaunchedEffect(pager, pageIds) {
                var moved = false
                snapshotFlow { Triple(pager.isScrollInProgress, pager.settledPage, requested) }.collect { (moving, page, request) ->
                    if (moving) moved = true
                    if (!moving && moved && request == null) {
                        pageIds.getOrNull(page)?.let { selection = it }
                        moved = false
                    }
                }
            }
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize().hukoriMainPagerGestureOwner(),
                key = { pageIds[it] }, userScrollEnabled = groupId.isEmpty() && active && !opening,
                flingBehavior = PagerDefaults.flingBehavior(pager, snapAnimationSpec = PagerNavigationSpringSpec),
                overscrollEffect = null) { page ->
                val branchId = pageIds[page]
                val branch = spec.branches.find { it.id == branchId }
                val block = if (branchId == "default") spec.fallback else branch?.block
                if (block == null || groupId.isNotEmpty() && activeGroup == null) return@HorizontalPager
                val conditions = branch?.takeIf { isIf || spec.mode == FlowMode.CONDITIONS }?.let {
                    activeGroup ?: FlowEditorLists.Group(it.condition, "branches/${it.id}/condition", 0)
                }
                tabs.SaveableStateProvider(branchId) {
                    val list = rememberLazyListState()
                    val enabled = LocalEntryActive.current && LocalHukoriContentActive.current && !busy && !opening &&
                        pager.settledPage == page && !pager.isScrollInProgress
                    CompositionLocalProvider(LocalHukoriContentActive provides enabled) {
                    LazyColumn(state = list, modifier = Modifier.fillMaxSize().testTag("flow_branch_editor")
                        .commandNodeSurfaces(list, MiuixTheme.colorScheme.surfaceContainer, side),
                        contentPadding = PaddingValues(start = side, end = side, bottom = pageBottomInset + 12.dp)) {
                        if (testBanner != null) item("flow_test_banner") {
                            Box(Modifier.padding(bottom = 12.dp)) { testBanner() }
                        }
                        if (isApplicationSet && groupId.isEmpty()) item("application-set") {
                            CompositionLocalProvider(LocalNodeEditKey provides edit.key) {
                                FormBlocks(Modifier.formItemGap(12.dp)) {
                                    ApplicationSetChoiceField(vm, spec.applicationSetId) { id -> setSpec { it.copy(applicationSetId = id) } }
                                }
                            }
                        }
                        if (!isApplicationSet && groupId.isEmpty()) item("branch-options") {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) {
                                    MetaText(if (branch == null) fallbackTitle else flowBranchLabel(isIf, branches.indexOf(branch).coerceAtLeast(0), branch))
                                }
                                FlowMenu("MoreVert", "分支选项", "flow_branch_menu", buildList {
                                    if (branch != null) {
                                        add(menuItem("重命名", controlIcon("material:Edit")) { rename = FlowRename(branch.id, branch.name) })
                                        add(menuItem("生成分支副本", AppSymbols.AddCircle, branches.size < 64) {
                                            if (change { owner -> EditorCollections.copyEntry(owner, "branches", branch.id) }) {
                                                selection = FlowCapabilities.parse(requireNotNull(edit.editorValue.node)).branches.last().id
                                            }
                                        })
                                        add(menuItem(if (branch.enabled) "停用分支" else "启用分支", if (branch.enabled) AppSymbols.Pause else AppSymbols.Play) { setBranch(branch.id) { it.copy(enabled = !it.enabled) } })
                                        if (!isIf && spec.policy == FlowPolicy.ALL) add(menuItem("命中后停止", controlIcon("material:Stop"), selected = branch.stopAfterMatch) { setBranch(branch.id) { it.copy(stopAfterMatch = !it.stopAfterMatch) } })
                                        add(menuItem("排序", controlIcon("material:Sort"), branches.size > 1) { openCollection("branches", order = true) })
                                    }
                                    add(menuItem("删除${if (branch == null) fallbackTitle else "分支"}", controlIcon("material:Delete"), branch == null || branches.size > 1) {
                                        val branchLabel = if (branch == null) fallbackTitle else flowBranchLabel(isIf, branches.indexOf(branch).coerceAtLeast(0), branch)
                                        val previous = ids[(ids.indexOf(branchId) - 1).coerceAtLeast(0)].takeUnless { it == branchId } ?: ids.getOrNull(1).orEmpty()
                                        val removed = if (branch == null) removeWithTargetedUndo(branchLabel, onRestore = { selection = "default" }) { owner ->
                                            val currentSpec = FlowCapabilities.parse(owner)
                                            val removedFallback = currentSpec.fallback ?: return@removeWithTargetedUndo null
                                            val removedNames = owner.editor.collections.filterKeys { it.startsWith("fallback/") }
                                            val keptNames = owner.editor.collections.filterKeys { !it.startsWith("fallback/") }
                                            val next = FlowCapabilities.withSpec(owner.copy(editor = owner.editor.copy(collections = keptNames)), currentSpec.copy(fallback = null))
                                            next to { cur ->
                                                val curSpec = FlowCapabilities.parse(cur)
                                                if (curSpec.fallback != null) cur else FlowCapabilities.withSpec(
                                                    cur.copy(editor = cur.editor.copy(collections = cur.editor.collections + removedNames)),
                                                    curSpec.copy(fallback = removedFallback),
                                                )
                                            }
                                        } else removeWithTargetedUndo(branchLabel, onRestore = { selection = branchId }) { owner ->
                                            val rows = EditorCollections.entries(owner, "branches")
                                            val idx = rows.indexOfFirst { it.id == branchId }
                                            require(rows.size > 1 && idx >= 0)
                                            val removedValue = rows[idx].value
                                            val removedNames = owner.editor.collections.filterKeys { it.startsWith("branches/$branchId/") }
                                            val next = EditorCollections.set(owner, "branches", rows.filterNot { it.id == branchId }.map { it.value })
                                            next to { cur ->
                                                val curRows = EditorCollections.entries(cur, "branches")
                                                if (curRows.any { it.id == branchId }) cur
                                                else EditorCollections.insertEntry(cur, "branches", removedValue, idx)
                                                    .let { it.copy(editor = it.editor.copy(collections = it.editor.collections + removedNames)) }
                                            }
                                        }
                                        if (removed) { selection = previous; tabs.removeState(branchId) }
                                    })
                                })
                            }
                        }
                        if (!isIf && spec.mode == FlowMode.VALUE && groupId.isEmpty()) item("value-match") {
                            FormBlocks {
                                FormFields { FlowValueInput("Switch 匹配值", spec.selector, "flow.${node.id}.selector") { value -> setSpec { it.copy(selector = value) } } }
                                if (branch != null) FlowMatchFields(branch) { match -> setBranch(branch.id) { it.copy(match = match) } }
                            }
                        }
                        if (conditions != null) {
                            val group = conditions.value
                            val address = "${conditions.address}/children"
                            val target = InsertionTarget(CapabilityKind.CONDITION, containerId = node.id, branchId = branchId, groupId = group.id)
                            val rows = FlowEditorLists.children(group).map { entry ->
                                FlowListRow(entry.node?.id ?: entry.id, entry.node, entry.takeIf { it.node == null }, entry.editor.name.ifBlank { entry.node?.editor?.name.orEmpty() })
                            }
                            item("section:${target.kind}") {
                                val combination = when {
                                    group.invert -> if (group.mode == ConditionMode.ALL) " / 非全部满足" else " / 均不满足"
                                    group.mode == ConditionMode.ANY -> " / 任一满足"
                                    else -> ""
                                }
                                CommandSectionTitle(sectionTitle(address, "条件") + combination) {
                                    EditorIcon("AccountTree", "添加条件组", enabled = enabled && conditions.depth < 15 && rows.size < 64, tag = "flow_add_group") { addGroup(target, address) }
                                    FlowMenu("FilterAlt", "条件组合", "flow_condition_options", buildList {
                                        ConditionMode.entries.forEach { mode -> add(menuItem(if (mode == ConditionMode.ALL) "全部满足" else "任一满足", controlIcon("material:FilterAlt"), selected = group.mode == mode) { updateGroup(branchId, conditions) { it.copy(mode = mode) } }) }
                                        add(menuItem("组合取反", controlIcon("material:SwapHoriz"), selected = group.invert) { updateGroup(branchId, conditions) { it.copy(invert = !it.invert) } })
                                        add(renameSection(address))
                                    })
                                }
                            }
                            flowNodeRows(vm, draft, target, address, rows, enabled, open, { change(it) }, { label, remove -> removeWithTargetedUndo(label, remove = remove) }, ::renameEntry,
                                order = { openCollection(address, order = true) }, editGroup = { openCollection(address, it) }, onTestRun = onTestRun)
                        }
                        if (groupId.isEmpty()) {
                            val target = InsertionTarget(CapabilityKind.ACTION, containerId = node.id, branchId = branchId)
                            val address = if (branch == null) "fallback/actions" else "branches/$branchId/block/actions"
                            item("section:${target.kind}") {
                                val role = if (branch != null && isIf) "就执行" else "动作"
                                CommandSectionTitle(sectionTitle(address, role) + if (!isApplicationSet && block.execution == FlowExecution.PARALLEL) " / 并发" else "") {
                                    if (isApplicationSet) FlowMenu("MoreVert", "动作分组操作", "flow_execution_options", listOf(renameSection(address)))
                                    else FlowMenu("MoreVert", "动作执行方式", "flow_execution_options", FlowExecution.entries.map { mode ->
                                        menuItem(mode.label(), controlIcon("material:AccountTree"), selected = block.execution == mode) {
                                            if (branch != null) setBranch(branch.id) { it.copy(block = it.block.copy(execution = mode)) }
                                            else setSpec { it.copy(fallback = requireNotNull(it.fallback).copy(execution = mode)) }
                                        }
                                    } + renameSection(address))
                                }
                                if (!isApplicationSet) FlowExecutionHelp(block.execution)
                            }
                            flowNodeRows(vm, draft, target, address, block.actions.map { FlowListRow(it.id, it, null, it.editor.name) }, enabled, open, { change(it) }, { label, remove -> removeWithTargetedUndo(label, remove = remove) }, ::renameEntry,
                                order = { openCollection(address, order = true) }, editGroup = {}, onTestRun = onTestRun)
                        }
                    }
                }
            }
        }
        }
        overlay()
        RetainedPopup(rename) { request, visible, finished ->
            var text by rememberSaveable(request) { mutableStateOf(request.name) }
            var confirmDiscard by remember(request) { mutableStateOf(false) }
            val action = rememberPopupAction(visible)
            fun saveRename() {
                action.execute {
                    if (change { owner ->
                            if (request.collection) {
                                EditorCollections.entries(owner, request.rowId)
                                val names = owner.editor.collections - request.rowId
                                owner.copy(editor = owner.editor.copy(collections = if (text.isBlank()) names else names + (request.rowId to text)))
                            } else if (request.target != null) FlowEditorLists.rename(owner, request.target, request.rowId, text)
                            else {
                                val row = EditorCollections.entries(owner, "branches").single { it.id == request.rowId }
                                EditorCollections.update(owner, "branches", row.id, EditorCollections.named(row, text))
                            }
                        }) rename = null
                }
            }
            fun requestDismiss() {
                if (text != request.name) confirmDiscard = true else action.execute { rename = null }
            }
            FormOverlayDialog(scrollHeader = true, show = visible, title = "重命名", onDismissRequest = ::requestDismiss, onDismissFinished = { confirmDiscard = false; action.finish(); finished() }) {
                FormDialogBody(actions = {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        HukoriDialogButton("取消", ::requestDismiss, Modifier.weight(1f))
                        HukoriDialogButton("确定", ::saveRename, Modifier.weight(1f), enabled = text.length <= 256, primary = true)
                    }
                }) { EditorField("名称", text) { text = it } }
            }
            FormOverlayDialog(
                show = confirmDiscard && visible,
                title = "放弃修改？",
                summary = "新名称尚未保存。",
                onDismissRequest = { confirmDiscard = false },
                renderInRootScaffold = false,
            ) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    HukoriDialogButton("继续编辑", { confirmDiscard = false }, Modifier.fillMaxWidth(), primary = true)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        HukoriDialogButton("放弃修改", { confirmDiscard = false; action.execute { rename = null } }, Modifier.weight(1f), destructive = true)
                        HukoriDialogButton("保存", { confirmDiscard = false; if (text.length <= 256) saveRename() }, Modifier.weight(1f), enabled = text.length <= 256)
                    }
                }
            }
        }
    }
}

@Composable private fun FlowMatchFields(branch: FlowBranch, set: (FlowMatch) -> Unit) {
    val match = branch.match
    FormBlocks {
        FormPreferences { CapabilityChoice("比较方式", match.operator.name, FlowOperator.entries.map { it.name }, { FlowOperator.valueOf(it).label() }) { set(match.copy(operator = FlowOperator.valueOf(it))) } }
        FormFields {
            FlowValueInput(if (match.operator == FlowOperator.ONE_OF) "匹配值数组" else "比较值", match.value, "flow.${branch.id}.value") { set(match.copy(value = it)) }
            HukoriReveal(match.operator == FlowOperator.RANGE, scene = HukoriDisclosureScene.DependentField) {
                FlowValueInput("区间上限", match.upper, "flow.${branch.id}.upper") { set(match.copy(upper = it)) }
            }
        }
    }
}

internal fun LazyListScope.flowNodeRows(vm: HukoriViewModel, draft: RuleDraft, target: InsertionTarget, address: String,
    rows: List<FlowListRow>, enabled: Boolean, open: (Route) -> Unit, change: ((ScriptNode) -> ScriptNode) -> Unit,
    removeWithUndo: (String, (ScriptNode) -> Pair<ScriptNode, (ScriptNode) -> ScriptNode>?) -> Unit,
    rename: (InsertionTarget, String, String) -> Unit, order: () -> Unit, editGroup: (String) -> Unit,
    onTestRun: ((RuleDefinition, Boolean) -> Unit)? = null) {
    itemsIndexed(rows, key = { _, row -> "${target.kind}:${row.id}" }, contentType = { index, _ -> CommandNodeSurfacePart(target.kind, first = index == 0) }) { _, row ->
        val fragment = row.node?.let { NodeFragment(target.kind, node = it) }
        val itemLabel = row.alias.ifBlank { fragment?.let { nodeTitle(it, vm) } ?: row.group?.editor?.name?.ifBlank { "条件组" } ?: target.kind.editorLabel() }
        val remove: () -> Unit = {
            removeWithUndo(itemLabel) { owner ->
                val (base, path) = FlowEditorLists.collection(owner, target)
                val entries = EditorCollections.entries(base, path)
                val idx = entries.indexOfFirst { FlowEditorLists.rowId(it) == row.id || it.id == row.id }
                if (idx < 0) return@removeWithUndo null
                val removedEntry = entries[idx]
                val removedNames = base.editor.collections.filterKeys { it.startsWith("$path/${removedEntry.id}/") }
                val next = FlowEditorLists.remove(owner, target, row.id)
                next to { cur ->
                    val (curBase, curPath) = FlowEditorLists.collection(cur, target)
                    val curEntries = EditorCollections.entries(curBase, curPath)
                    if (curEntries.any { it.id == removedEntry.id }) cur
                    else EditorCollections.insertEntry(curBase, curPath, removedEntry.value, idx)
                        .let { it.copy(editor = it.editor.copy(collections = it.editor.collections + removedNames)) }
                }
            }
        }
        val extras = buildList {
            add(menuItem("排序", controlIcon("material:Sort"), rows.size > 1, click = order))
            add(menuItem("生成副本", AppSymbols.AddCircle, rows.size < 64) {
                change { owner -> val (base, path) = FlowEditorLists.collection(owner, target); val entry = EditorCollections.entries(base, path).first { FlowEditorLists.rowId(it) == row.id }; EditorCollections.copyEntry(base, path, entry.id) }
            })
            add(menuItem("重命名", controlIcon("material:Edit")) { rename(target, row.id, row.alias) })
        }
        if (fragment != null) CommandNodeRow(vm, draft, fragment, Modifier.animateItem(), open, enabled, target, extras, remove, row.alias, onTestRun = onTestRun)
        else row.group?.let { group ->
            val label = group.editor.name.ifBlank { "条件组" }
            Row(Modifier.fillMaxWidth().animateItem().testTag("flow_group_${group.id}").clickable(enabled = enabled) { editGroup(group.id) }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(controlIcon("material:AccountTree"), null, Modifier.size(24.dp), tint = MiuixTheme.colorScheme.primary)
                }
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) { Text(label); MetaText((if (group.invert) "取反 / " else "") + (if (group.mode == ConditionMode.ALL) "全部满足" else "任一满足") + " / ${group.children.size} 项") }
                val adjacent = listOf(false, true).flatMap { after ->
                    val position = if (after) "下方" else "上方"
                    val anchored = target.copy(anchorId = group.id, after = after)
                    listOf(menuItem("在${position}插入", controlIcon("material:Add"), rows.size < 64) { open(Route.Capabilities(target.kind, draft.key, insertion = anchored)) },
                        menuItem("在${position}粘贴", controlIcon("material:ContentPaste"), rows.size < 64) { pasteNodes(vm, draft, anchored, open) })
                }
                var groupMenuOpen by remember(group.id) { mutableStateOf(false) }
                Box {
                    HukoriIconAction(
                        icon = AppSymbols.More,
                        label = "$label 菜单",
                        modifier = Modifier.testTag("flow_group_menu_${group.id}"),
                        enabled = enabled,
                        onClick = { groupMenuOpen = true },
                    )
                    CommandPopup(
                        show = groupMenuOpen,
                        dismiss = { groupMenuOpen = false },
                        entries = listOf(
                            DropdownEntry(adjacent),
                            DropdownEntry(
                                extras + menuItem("组合取反", controlIcon("material:SwapHoriz"), selected = group.invert) {
                                    change { owner -> val entry = EditorCollections.entries(owner, address).first { it.id == group.id }; EditorCollections.update(owner, address, entry.id, EditorCollections.toggle(entry, true)) }
                                },
                            ),
                            DropdownEntry(listOf(menuItem("删除", AppSymbols.Delete, click = remove))),
                        ),
                    )
                }
            }
        }
    }
    item("add:${target.kind}", contentType = CommandNodeSurfacePart(target.kind, first = rows.isEmpty(), last = true)) {
        CommandAddNodes(vm, draft, target, open, enabled && rows.size < 64)
    }
}
