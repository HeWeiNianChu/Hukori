package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.ApplicationSetManagementDraft
import com.hewei.hukori.data.ApplicationSetMemberDraft
import com.hewei.hukori.data.ApplicationSetDraftKeys
import com.hewei.hukori.model.ApplicationSet
import com.hewei.hukori.model.ApplicationSetCapabilities
import com.hewei.hukori.model.ApplicationSetsSettings
import com.hewei.hukori.store.SearchIndex
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ApplicationSetManagementPage(vm: HukoriViewModel, draftKey: String, back: () -> Unit, open: (Route) -> Unit) {
    val scope = rememberCoroutineScope()
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var session by remember(draftKey) { mutableStateOf<MutableStateFlow<ApplicationSetManagementDraft>?>(null) }
    var query by rememberSaveable(draftKey) { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(draftKey) {
        if (session == null) {
            val owner=currentCoroutineContext()
            withContext(NonCancellable) {
                try {
                    val opened=withContext(Dispatchers.IO) { vm.repo.openApplicationSetManagementDraft(draftKey) }
                    if(owner.isActive)session=opened
                    else withContext(Dispatchers.IO) { vm.repo.discardApplicationSetManagementDraft(draftKey) }
                } catch(t:CancellationException) { throw t }
                catch(t:Throwable) { if(owner.isActive)error=t.message ?: "无法打开应用集" }
            }
        }
    }
    val state = session?.collectAsState()
    val draft = state?.value

    fun leave() {
        if (!active || busy) return
        // The retained back callback must read the live draft at invocation.
        val changed = session?.value?.let { it.working != it.baseline } == true
        if (changed) discard = true else scope.launch {
            busy = true
            try {
                withContext(Dispatchers.IO) { vm.repo.discardApplicationSetManagementDraft(draftKey) }
                if(active)back()
            } catch(t:CancellationException) { throw t }
            catch(t:Throwable) { if(active)error=t.message ?: "无法关闭应用集草稿" }
            finally { busy=false }
        }
    }
    TransientBackHandler(active && !discard && !busy, ::leave)

    val undo = LocalHukoriUndo.current
    var alive by remember(draftKey, undo) { mutableStateOf(true) }
    var ownedUndoId by remember(draftKey, undo) { mutableStateOf<Long?>(null) }
    DisposableEffect(draftKey, undo) {
        onDispose {
            alive = false
            ownedUndoId?.let { undo?.commitPending(it) }
        }
    }
    val catalog = rememberApplicationCatalog(vm, active && !busy, modules = true)
    val builtinCounts = catalog.rows.builtinCounts
    val browseList = rememberLazyListState()
    val searchList = rememberLazyListState()
    SearchPage("应用集", query, { query = it }, searchLabel = "搜索应用集", searchScrollOffset = {
        if (searchList.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchList.firstVisibleItemScrollOffset.toFloat()
    }, back = ::leave, actions = {
        TopBarIconButton(
            icon = AppSymbols.Add,
            contentDescription = "新建应用集",
            enabled = draft != null && !busy,
            modifier = Modifier.testTag("application_set_create"),
            onClick = {
                if (active && !busy) open(Route.ApplicationSetItem(draftKey, java.util.UUID.randomUUID().toString(), create = true))
            },
        )
        TopBarIconButton(
            icon = AppSymbols.Ok,
            contentDescription = "保存应用集",
            enabled = draft != null && !busy,
            modifier = Modifier.testTag("application_set_manager_save"),
            onClick = {
                if (draft == null || !active || busy) return@TopBarIconButton
                busy = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { vm.repo.saveApplicationSetManagementDraft(draftKey) }
                        if (active) back()
                    } catch (t: CancellationException) {
                        throw t
                    } catch (t: Throwable) {
                        if (active) error = t.message ?: "应用集保存失败"
                    } finally {
                        busy = false
                    }
                }
            },
        )
    }) { padding, searching ->
        val needle = if (searching) SearchIndex.fold(query) else ""
        LazyColumn(
            Modifier.fillMaxSize().imePadding()
                .testTag(if (searching) "application_set_manager_search_list" else "application_set_manager_browse_list"),
            state = if (searching) searchList else browseList,
            contentPadding = searchResultPadding(padding, bottomExtra = 12.dp + pageBottomInset, top = 8.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            if (draft == null) {
                item("loading") {
                    Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) {
                        if (error.isBlank()) InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) else HintText(error, true)
                    }
                }
            } else {
                item("builtin-heading") { SectionTitle("预设应用集") }
                items(ApplicationSetCapabilities.builtins.filter { needle.isBlank() || SearchIndex.fold("${it.name} ${it.id}").contains(needle) }, key = { "builtin:${it.id}" }) { set ->
                    val count = builtinCounts[set.id]?.takeIf { catalog.ready && (set.id != ApplicationSetCapabilities.XPOSED || catalog.modulesReady) }
                    val summaryText = if (count != null) "预设 / 只读 / $count 个应用" else "预设 / 只读"
                    Card(Modifier.animateItem().fillMaxWidth().padding(bottom = 12.dp)) {
                        top.yukonga.miuix.kmp.preference.ArrowPreference(
                            title = set.name,
                            summary = summaryText,
                            startAction = {
                                Box(Modifier.padding(end = 10.dp), contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = builtinApplicationSetIcon(set.id),
                                        contentDescription = null,
                                        tint = MiuixTheme.colorScheme.primary,
                                        modifier = Modifier.size(28.dp),
                                    )
                                }
                            },
                            endActions = {
                                MetaText(set.id)
                            },
                            onClick = { open(Route.BuiltinApplicationSetDetail(set.id)) },
                        )
                    }
                }
                item("custom-heading") { SectionTitle("自定义应用集") }
                val sets = draft.working.sets.filter { needle.isBlank() || SearchIndex.fold("${it.name} ${it.description} ${it.id}").contains(needle) }
                item("custom-empty") {
                    HukoriReveal(sets.isEmpty(), scene = HukoriDisclosureScene.DependentField) {
                        HintText(if (draft.working.sets.isEmpty()) "暂无自定义应用集" else "没有匹配的应用集")
                    }
                }
                items(sets, key = { "custom:${it.id}" }) { set ->
                    Card(Modifier.animateItem().fillMaxWidth().padding(bottom = 12.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            BasicComponent(
                                title = set.name,
                                summary = buildString {
                                    append("${set.packages.size} 个应用")
                                    if (set.description.isNotBlank()) append(" / ${set.description}")
                                },
                                startAction = {
                                    AppIconPreviewStrip(
                                        packageNames = set.packages,
                                        modifier = Modifier.padding(end = 10.dp),
                                    )
                                },
                                modifier = Modifier.weight(1f),
                                onClick = { open(Route.ApplicationSetItem(draftKey, set.id)) },
                            )
                            EditorIcon("Edit", "编辑${set.name}", tag = "application_set_edit_${set.id}") {
                                open(Route.ApplicationSetItem(draftKey, set.id))
                            }
                            EditorIcon("Delete", "删除${set.name}", tag = "application_set_delete_${set.id}") {
                                if (!active || busy) return@EditorIcon
                                runCatching {
                                    val current = requireNotNull(session).value
                                    val removedIndex = current.working.sets.indexOfFirst { it.id == set.id }
                                    check(removedIndex >= 0) { "应用集已不存在" }
                                    val removed = current.working.sets[removedIndex]
                                    vm.repo.updateApplicationSetManagementDraft(
                                        draftKey,
                                        current.copy(working = ApplicationSetCapabilities.delete(current.working, set.id)),
                                    )
                                    ownedUndoId = undo?.showUndo("已删除「${removed.name}」", onUndo = restore@{
                                        ownedUndoId = null
                                        if (!alive || !active || busy) return@restore
                                        runCatching { vm.repo.restoreDeletedApplicationSet(draftKey, removed, removedIndex) }
                                            .onFailure { error = it.message ?: "无法撤销删除应用集" }
                                    }, onCommit = { ownedUndoId = null })
                                }.onFailure { error = it.message ?: "无法删除应用集" }
                            }
                        }
                    }
                }
            }
            item("error") { HukoriReveal(error.isNotBlank() && draft != null, scene = HukoriDisclosureScene.ValidationMessage) { HintText(error, true) } }
        }
        ApplicationSetDecisionDialog(show=discard && active,
            title = "放弃应用集修改？",
            summary = "本次管理草稿中的修改将被丢弃。",
            dismiss = { discard = false },
            confirmLabel = "放弃修改",
            confirm = {
                if (active && !busy) scope.launch {
                    busy = true
                    try {
                        withContext(Dispatchers.IO) { vm.repo.discardApplicationSetManagementDraft(draftKey) }
                        if(active) { discard=false;back() }
                    } catch(t:CancellationException) { throw t }
                    catch(t:Throwable) { if(active)error=t.message ?: "无法放弃应用集修改" }
                    finally { busy=false }
                }
            },
        )
    }
}

@Composable
internal fun ApplicationSetItemPage(vm: HukoriViewModel, draftKey: String, setId: String, create: Boolean, back: () -> Unit) {
    val scope = rememberCoroutineScope()
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val childKey = remember(draftKey, setId) { ApplicationSetDraftKeys.member(draftKey, setId) }
    val profile = rememberPickerProfile(vm)
    val catalog = rememberProfileCatalog(vm, profile, active)
    val apps = catalog.entries.takeIf { catalog.ready || it.isNotEmpty() }
    val directoryError = catalog.failure?.let { it.message ?: "应用目录读取失败" }.orEmpty()
    var session by remember(childKey) { mutableStateOf<MutableStateFlow<ApplicationSetMemberDraft>?>(null) }
    var query by rememberSaveable(childKey) { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(draftKey, setId, create) {
        if (session == null) {
            val owner=currentCoroutineContext()
            withContext(NonCancellable) {
                try {
                    val opened=withContext(Dispatchers.IO) { vm.repo.openApplicationSetMemberDraft(draftKey,setId,create) }
                    if(owner.isActive)session=opened
                    else withContext(Dispatchers.IO) { vm.repo.discardApplicationSetMemberDraft(draftKey,setId) }
                } catch(t:CancellationException) { throw t }
                catch(t:Throwable) { if(owner.isActive)error=t.message ?: "无法打开应用集" }
            }
        }
    }

    val state = session?.collectAsState()
    val member = state?.value
    val name = member?.workingName.orEmpty()
    val packages = member?.workingPackages.orEmpty()
    val needle = SearchIndex.fold(query)
    val rawShown = rememberApplicationSearch(vm, catalog, needle, active, profile.selected)
    var showSystemApps by rememberSaveable(childKey) { mutableStateOf(false) }
    var showSelectedOnly by rememberSaveable(childKey) { mutableStateOf(false) }
    var manualDialogOpen by rememberSaveable(childKey) { mutableStateOf(false) }
    var manualDraft by rememberSaveable(childKey) { mutableStateOf("") }
    var refreshing by remember { mutableStateOf(false) }
    val shown = remember(rawShown, showSystemApps, showSelectedOnly, packages, profile.selected) {
        filterAndSortApplications(
            rawShown,
            showSystemApps,
            hasSelection = packages.isNotEmpty(),
            showSelectedOnly = showSelectedOnly,
        ) { entry ->
            profile.selectedKey(entry.application.packageName, packages) in packages
        }
    }

    fun updateMember(next: ApplicationSetMemberDraft) {
        if (!active || busy) return
        runCatching { vm.repo.updateApplicationSetMemberDraft(draftKey, setId, next) }
            .onFailure { error = it.message ?: "应用集条目无效" }
    }

    suspend fun discardDraft(): Boolean {
        if (!active || busy) return false
        busy = true
        try {
            withContext(Dispatchers.IO) { vm.repo.discardApplicationSetMemberDraft(draftKey, setId) }
            if (active) { back(); return true }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            if (active) error = t.message ?: "无法关闭应用集条目"
        } finally {
            busy = false
        }
        return false
    }
    fun leave() {
        if (!active || busy) return
        // A callable reference can outlive the composition that created it.
        // Never decide whether to discard from a captured pristine snapshot.
        val dirty = session?.value?.let { current ->
            current.workingName != current.baselineName.orEmpty() ||
                current.workingDescription != current.baselineDescription ||
                current.workingPackages != current.baselinePackages
        } == true
        if (dirty) discard = true else scope.launch { discardDraft() }
    }
    TransientBackHandler(active && !discard && !busy, ::leave)

    val browseList = rememberLazyListState()
    val searchList = rememberLazyListState()
    SearchPage(
        if (create) "新建应用集" else name.ifBlank { "编辑应用集" },
        query,
        { query = it },
        searchLabel = "搜索应用或包名",
        stationary = true,
        searchScrollOffset = {
            if (searchList.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchList.firstVisibleItemScrollOffset.toFloat()
        },
        back = ::leave,
        actions = {
            ApplicationFilterMenu(
                showSystemApps = showSystemApps,
                onToggleSystemApps = { showSystemApps = it },
                enabled = member != null && !busy,
                showSelectedOnly = showSelectedOnly,
                onToggleSelectedOnly = { showSelectedOnly = it },
                onSelectAll = {
                    val current = session?.value ?: return@ApplicationFilterMenu
                    var next: Set<String> = current.workingPackages.toSet()
                    shown.forEach { entry -> next = profile.toggle(entry.application.packageName, next, true) }
                    updateMember(current.copy(workingPackages = next.toList()))
                },
                onDeselectAll = {
                    val current = session?.value ?: return@ApplicationFilterMenu
                    var next: Set<String> = current.workingPackages.toSet()
                    shown.forEach { entry -> next = profile.toggle(entry.application.packageName, next, false) }
                    updateMember(current.copy(workingPackages = next.toList()))
                },
                onInvertSelection = {
                    val current = session?.value ?: return@ApplicationFilterMenu
                    var next: Set<String> = current.workingPackages.toSet()
                    shown.forEach { entry ->
                        val pkg = entry.application.packageName
                        val wasSelected = profile.selectedKey(pkg, next) in next
                        next = profile.toggle(pkg, next, !wasSelected)
                    }
                    updateMember(current.copy(workingPackages = next.toList()))
                },
                onManualInput = {
                    manualDraft = session?.value?.workingPackages.orEmpty().joinToString("\n")
                    manualDialogOpen = true
                },
                onImportPackages = { raw ->
                    val current = session?.value ?: return@ApplicationFilterMenu
                    runCatching { ApplicationSetCapabilities.parsePackageDraft(raw) }
                        .onSuccess { imported ->
                            updateMember(current.copy(workingPackages = (current.workingPackages + imported).distinct()))
                            vm.notice.value = "已导入 ${imported.size} 个包名"
                        }
                        .onFailure { error = it.message ?: "剪贴板包名格式无效" }
                },
                onExportPackages = { session?.value?.workingPackages.orEmpty().joinToString("\n") },
                onNotice = { vm.notice.value = it },
            )
            TopBarIconButton(
                icon = AppSymbols.Ok,
                contentDescription = "确认应用集",
                enabled = member != null && !busy,
                modifier = Modifier.testTag("application_set_item_save"),
                onClick = {
                    val current = session?.value ?: return@TopBarIconButton
                    if (!active || busy) return@TopBarIconButton
                    busy = true
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                vm.repo.updateApplicationSetMemberDraft(draftKey, setId, current)
                                vm.repo.applyApplicationSetMemberDraft(draftKey, setId)
                            }
                            if (active) back()
                        } catch (t: CancellationException) {
                            throw t
                        } catch (t: Throwable) {
                            if (active) error = t.message ?: "应用集条目保存失败"
                        } finally {
                            busy = false
                        }
                    }
                },
            )
        },
    ) { padding, searching ->
        ApplicationRefreshContainer(
            isRefreshing = refreshing,
            onRefresh = {
                if (!refreshing) {
                    refreshing = true
                    vm.repo.prepareApplicationCatalog(false)
                    scope.launch {
                        delay(350)
                        refreshing = false
                    }
                }
            },
            topPadding = padding.calculateTopPadding(),
        ) {
            LazyColumn(
                Modifier.fillMaxSize().padding(if (searching) PaddingValues(0.dp) else padding).consumeWindowInsets(padding).imePadding(),
                state = if (searching) searchList else browseList,
                contentPadding = if (searching) searchResultPadding(padding, bottomExtra = 12.dp + pageBottomInset) else PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 24.dp + pageBottomInset),
            ) {
                if (member == null) item("loading") {
                    Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) {
                        if (error.isBlank()) InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) else HintText(error.ifBlank { directoryError }, true)
                    }
                } else {
                    item("fields") {
                        FormFields(Modifier.formItemGap(6.dp)) {
                            EditorField("应用集名称", name, change = { updateMember(member.copy(workingName = it)) })
                            EditorField("描述", member.workingDescription, multiline = true, change = { updateMember(member.copy(workingDescription = it)) })
                        }
                    }
                    val installed = catalog.rows.byPackage.keys
                    val missing = packages.filter { profile.missing(it, installed, catalog.ready) }
                    items(missing, key = { "missing:$it" }) { pkg ->
                        ApplicationSelectCardRow(
                            appName = pkg,
                            packageName = pkg,
                            summary = if (profile.unavailable(pkg)) "所属资料暂不可用" else "当前未安装",
                            selected = true,
                            multi = true,
                            missing = true,
                            modifier = Modifier.animateItem(),
                            onToggle = { checked -> if (!checked) updateMember(requireNotNull(member).copy(workingPackages = packages - pkg)) },
                        )
                    }
                    item("profile") { PickerProfileChoice(profile, active && !busy) }
                    if (apps != null) {
                        val visibleSelected = shown.count { profile.selectedKey(it.application.packageName, packages) in packages }
                        item("count") {
                            ApplicationListCountHeader(
                                selectedCount = visibleSelected,
                                totalCount = shown.size,
                            )
                        }
                    }
                    items(shown, key = { it.application.packageName }) { entry ->
                        val pkg = profile.selectedKey(entry.application.packageName, packages)
                        ApplicationSelectCardRow(
                            appName = entry.application.label,
                            packageName = entry.application.packageName,
                            selected = pkg in packages,
                            multi = true,
                            modifier = Modifier.animateItem(),
                            onToggle = { checked ->
                                val next = profile.toggle(pkg, packages, checked).toList()
                                updateMember(requireNotNull(member).copy(workingPackages = next))
                            },
                        )
                    }
                    item("empty") {
                        HukoriReveal(apps != null && shown.isEmpty(), scene = HukoriDisclosureScene.DependentField) {
                            HintText(if (showSelectedOnly) "当前没有已选中的应用" else "没有匹配的应用")
                        }
                    }
                    item("error") { HukoriReveal((error.isNotBlank() || directoryError.isNotBlank()), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error.ifBlank { directoryError }, true) } }
                }
            }
        }
        FormOverlayDialog(
            show = manualDialogOpen && active,
            title = "手动输入包名",
            onDismissRequest = { manualDialogOpen = false },
            scrollHeader = true,
        ) {
            FormDialogBody(
                actions = {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TextButton(
                            text = "取消",
                            onClick = { manualDialogOpen = false },
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            text = "确定",
                            onClick = {
                                val current = session?.value
                                if (current != null) {
                                    runCatching { ApplicationSetCapabilities.parsePackageDraft(manualDraft) }
                                        .onSuccess {
                                            updateMember(current.copy(workingPackages = it))
                                            manualDialogOpen = false
                                        }
                                        .onFailure { error = it.message ?: "应用包名输入无效" }
                                } else {
                                    manualDialogOpen = false
                                }
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                        )
                    }
                },
            ) {
                FormFields {
                    EditorField(
                        "应用包名 / 每行一个",
                        manualDraft,
                        multiline = true,
                        change = { manualDraft = it },
                    )
                }
            }
        }
        ApplicationSetDecisionDialog(
            show = discard && active,
            title = "放弃条目修改？",
            summary = "未确认的名称、描述和成员不会应用到管理草稿。",
            dismiss = { discard = false },
            confirmLabel = "放弃修改",
            confirm = { if (active && !busy) scope.launch { if (discardDraft() && active) discard = false } },
        )
    }


}

@Composable
internal fun BuiltinApplicationSetDetailPage(
    vm: HukoriViewModel,
    setId: String,
    back: () -> Unit,
) {
    val builtin = remember(setId) { ApplicationSetCapabilities.builtins.firstOrNull { it.id == setId } }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun acceptsInput() = alive && active
    val scope = rememberCoroutineScope()
    val profile = rememberPickerProfile(vm)
    val catalog = rememberProfileCatalog(vm, profile, active, modules = setId == ApplicationSetCapabilities.XPOSED)
    var query by rememberSaveable(setId) { mutableStateOf("") }
    var refreshing by remember { mutableStateOf(false) }
    val needle = SearchIndex.fold(query)
    val rawEntries = rememberApplicationSearch(vm, catalog, needle, active, profile.selected)
    val members = remember(rawEntries, setId) {
        when (setId) {
            ApplicationSetCapabilities.ALL -> rawEntries
            ApplicationSetCapabilities.SYSTEM -> rawEntries.filter { it.application.isSystem }
            ApplicationSetCapabilities.USER -> rawEntries.filter { !it.application.isSystem }
            ApplicationSetCapabilities.XPOSED -> rawEntries.filter { it.application.isXposedModule }
            else -> emptyList()
        }
    }
    val browseList = rememberLazyListState()
    val searchList = rememberLazyListState()
    val context = androidx.compose.ui.platform.LocalContext.current

    SearchPage(
        title = builtin?.name ?: setId,
        query = query,
        onQueryChange = { if (acceptsInput()) query = it },
        searchLabel = "搜索应用或包名",
        back = back,
        searchScrollOffset = {
            if (searchList.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchList.firstVisibleItemScrollOffset.toFloat()
        },
        actions = {
            TopBarIconButton(
                icon = AppSymbols.Copy,
                contentDescription = "复制全部包名",
                enabled = active && members.isNotEmpty(),
                onClick = {
                    if (!acceptsInput()) return@TopBarIconButton
                    val text = members.joinToString("\n") { it.application.packageName }
                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("application_set_packages", text))
                    vm.notice.value = "已复制 ${members.size} 个包名"
                },
            )
        },
    ) { padding, searching ->
        ApplicationRefreshContainer(
            isRefreshing = refreshing,
            onRefresh = {
                if (acceptsInput() && !refreshing) {
                    refreshing = true
                    scope.launch {
                        try { refreshApplicationCatalog(vm, setId == ApplicationSetCapabilities.XPOSED) }
                        finally { refreshing = false }
                    }
                }
            },
            topPadding = padding.calculateTopPadding(),
        ) {
            LazyColumn(
                modifier = Modifier.fillMaxSize().imePadding(),
                state = if (searching) searchList else browseList,
                contentPadding = searchResultPadding(padding, bottomExtra = 12.dp + pageBottomInset, top = 8.dp),
            ) {
                item("profile") { PickerProfileChoice(profile, active) }
                val loadingCatalog = !catalog.ready && catalog.entries.isEmpty()
                if (loadingCatalog) {
                    item("loading") {
                        Box(
                            modifier = Modifier.fillParentMaxHeight(0.75f).fillMaxWidth(),
                            contentAlignment = Alignment.Center,
                        ) {
                            InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp)
                        }
                    }
                } else {
                    item("count") {
                        SmallTitle(text = "共 ${members.size} 个应用")
                    }
                    items(members, key = { it.application.packageName }) { entry ->
                        val app = entry.application
                        Card(Modifier.animateItem().fillMaxWidth().padding(bottom = 12.dp)) {
                            BasicComponent(
                                title = app.label,
                                summary = app.packageName,
                                startAction = {
                                    AppIcon(
                                        packageName = app.packageName,
                                        size = 40.dp,
                                        modifier = Modifier.padding(end = 12.dp),
                                    )
                                },
                                enabled = active,
                                onClick = {
                                    if (!acceptsInput()) return@BasicComponent
                                    val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("package_name", app.packageName))
                                    vm.notice.value = "已复制包名：${app.packageName}"
                                },
                            )
                        }
                    }
                    item("empty") {
                        HukoriReveal(members.isEmpty(), scene = HukoriDisclosureScene.DependentField) {
                            HintText(if (needle.isBlank()) "此预设应用集暂无符合条件的应用" else "没有匹配的应用")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ApplicationSetDecisionDialog(show: Boolean, onDismissFinished: (() -> Unit)? = null, title: String, summary: String, dismiss: () -> Unit, confirmLabel: String, confirm: () -> Unit) {
    FormOverlayDialog(show = show, title = title, summary = summary, scrollHeader = true, onDismissRequest = dismiss, onDismissFinished = onDismissFinished, renderInRootScaffold = false) {
        FormDialogBody(actions = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HukoriDialogButton("继续编辑", dismiss, Modifier.weight(1f))
                HukoriDialogButton(confirmLabel, confirm, Modifier.weight(1f), primary = true)
            }
        }) {
        }
    }
}
