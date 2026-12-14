package com.hewei.hukori.ui

import com.hewei.hukori.ipc.ApplicationDirectoryWire.ComponentKind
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
import com.hewei.hukori.data.CommandEditSession
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.store.SearchIndex
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.CheckboxLocation
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.preference.RadioButtonPreference

private fun serviceSelectionKey(provider: String) = when(provider) {
    in ApplicationServices.intentActions -> "component"
    ApplicationServices.KILL -> "processes"
    ApplicationServices.STOP_SERVICE, ApplicationServices.SERVICE_RUNNING, ApplicationServices.ACTIVITY_VISIBLE -> "components"
    else -> "packages"
}

private fun pickerValues(node: ScriptNode, packageField: String?) =
    if (packageField == null) ApplicationServices.values(node) else SystemControls.values(node) + node.component?.arguments.orEmpty()

@Composable internal fun ApplicationServicePickerPage(vm: HukoriViewModel, edit: NodeEditSession, back: () -> Unit, packageField: String? = null) {
    val draftKey = rememberSaveable(edit.key) { "application-services-picker:" + java.util.UUID.randomUUID() }
    var loaded by remember(draftKey) { mutableStateOf<CommandEditSession?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(draftKey) {
        val owner = currentCoroutineContext()
        withContext(NonCancellable) {
            try {
                val node = collectionBody(requireNotNull(edit.value.node), vm)
                val provider = ApplicationServices.provider(node)
                val key = packageField ?: serviceSelectionKey(provider)
                val value = pickerValues(node, packageField).filterKeys { it == key }
                val initial = RuleDefinition(id = draftKey, automatic = false, hook = null, actions = listOf(ScriptNode(id = "selection", configuration = value)))
                val child = withContext(Dispatchers.IO) { vm.repo.edits.open(draftKey, initial, false) }
                if(owner.isActive) loaded = child else { child.discard(); vm.repo.edits.retireClosed(draftKey) }
            } catch(t: Exception) { if(owner.isActive) error = t.message ?: "无法读取选择草稿" }
        }
    }
    val draft = loaded
    if(draft == null) {
        HukoriPage("选择应用 / 组件", back, fixedTitle = true) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                if(error.isBlank()) InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) else HintText(error, true)
            }
        }
        return
    }
    NodeInputScope(vm, edit) {
        ApplicationServicePickerContent(vm, edit, draft, back, packageField) { vm.repo.edits.retireClosed(draftKey) }
    }
}

@Composable private fun ApplicationServicePickerContent(vm: HukoriViewModel, edit: NodeEditSession, draft: CommandEditSession, back: () -> Unit, packageField: String?, retire: () -> Unit) {
    val node = collectionBody(requireNotNull(edit.value.node), vm)
    val provider = ApplicationServices.provider(node)
    val key = packageField ?: serviceSelectionKey(provider)
    val single = key == "component"
    val packagesOnly = key == "packages" || key == "excludedPackages"
    val services = provider in setOf(ApplicationServices.START_SERVICE, ApplicationServices.STOP_SERVICE, ApplicationServices.SERVICE_RUNNING)
    val processes = provider == ApplicationServices.KILL
    val original = remember(draft.key) { (draft.recovery.value?.baseline ?: draft.baseline).actions.single().configuration }
    val working by draft.working.collectAsState()
    val recovery by draft.recovery.collectAsState()
    val text = (working.actions.single().configuration[key] as? JsonPrimitive)?.content.orEmpty()
    val inputHistory=rememberSaveable(draft.key,key,saver=InputEditHistory.Saver) { InputEditHistory(text) }
    var priorInputModel by remember(inputHistory) { mutableStateOf(text) }
    SideEffect { if (priorInputModel != text) { priorInputModel = text; inputHistory.external(text) } }
    var searchVisible by remember { mutableStateOf(false) }
    var app by rememberSaveable(draft.key) { mutableStateOf("") }
    var query by rememberSaveable(draft.key) { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    var alive by remember { mutableStateOf(true) }
    var closing by remember { mutableStateOf(false) }
    var applied by remember { mutableStateOf(false) }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val scope = rememberCoroutineScope()
    val directoryActive = active && !closing && !applied && !draft.closed && !edit.closed && recovery == null
    val profile = rememberPickerProfile(vm)
    val catalog = rememberProfileCatalog(vm, profile, directoryActive)
    var candidates by remember(app, profile.selected, catalog.revision) { mutableStateOf<List<String>?>(emptyList()) }
    fun canonical(value: String) = if (packagesOnly || processes) value
        else runCatching { ApplicationServices.component(value).reference }.getOrDefault(value)
    val selected = remember(text) { text.lines().map(String::trim).filter(String::isNotBlank).map(::canonical).toSet() }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun accepts() = alive && active && !closing && !applied && !draft.closed && !edit.closed && recovery == null
    fun update(value: String) {
        if(accepts()) draft.update(draft.working.value.copy(actions = listOf(draft.working.value.actions.single().copy(configuration = mapOf(key to JsonPrimitive(value))))))
    }
    fun toggle(value: String, enabled: Boolean) {
        if (!accepts() || profile.selected == null) return
        val members = (draft.working.value.actions.single().configuration[key] as? JsonPrimitive)?.content.orEmpty()
            .lines().map(String::trim).filter(String::isNotBlank).map(::canonical)
        update(if (single) profile.key(value) else profile.toggle(value, members, enabled).joinToString("\n"))
    }
    fun close() {
        if(closing || !alive || !active) return
        closing = true
        scope.launch {
            try { withContext(NonCancellable) { draft.discard(); retire() }; if(alive && active) back() }
            catch(t: Exception) { if(alive) { error = t.message ?: "无法关闭选择草稿"; closing = false } }
        }
    }
    fun leave() { if(!closing && alive && active) { if(!applied && draft.working.value.actions.single().configuration != original) discard = true else close() } }
    fun save() {
        if(applied) { close(); return }
        if(!accepts()) return
        try {
            val fragment = edit.value; val current = requireNotNull(fragment.node)
            check(pickerValues(collectionBody(current, vm), packageField).filterKeys { it == key } == original) { "目标已在其他位置修改" }
            // Confirm the child draft even if the last edit has not recomposed the toolbar yet.
            val selection = draft.working.value.actions.single().configuration[key]?.jsonPrimitive?.content.orEmpty()
            if (packageField != null) ApplicationActions.packages(selection, deferred = true, allowEmpty = key == "excludedPackages")
            else if(!InputReferences.mayDeferValidation(selection)) {
                val rows = if(single) listOf(selection) else ApplicationServices.lines(selection)
                rows.forEach { value -> when {
                    packagesOnly -> require(ApplicationReference.validApplication(value)) { "应用包名无效" }
                    processes -> require(ApplicationReference.process(value) != null) { "进程名无效" }
                    else -> ApplicationServices.component(value)
                } }
            }
            val change = mapOf(key to JsonPrimitive(selection))
            edit.update(fragment.copy(node = current.component?.let { current.copy(component = it.copy(arguments = it.arguments + change), boundParameters = current.boundParameters - key) }
                ?: current.copy(configuration = current.configuration + change, boundParameters = current.boundParameters - key)))
            applied = true; close()
        } catch(t: Throwable) { error = t.message ?: "无法确认选择" }
    }
    fun recover(restore: Boolean) {
        if(!alive || !active || closing) return
        closing = true
        scope.launch {
            try { if(restore) draft.restoreRecovery() else draft.declineRecovery() }
            catch(t: Exception) { if(alive) error = t.message ?: "无法恢复选择草稿" }
            finally { if(alive) closing = false }
        }
    }
    TransientBackHandler(!discard, ::leave)
    val apps = catalog.entries.takeIf { catalog.ready || it.isNotEmpty() }
    val directoryError = catalog.failure?.let { it.message ?: "无法读取应用列表，可手动填写" }.orEmpty()
    LaunchedEffect(app, directoryActive, profile.selected, catalog.revision) {
        if(packagesOnly || !directoryActive || app.isBlank()) return@LaunchedEffect
        candidates = null
        try {
            val targetProfile = checkNotNull(profile.selected) { "所选资料暂不可用" }
            val kind = when { processes -> ComponentKind.PROCESS; services -> ComponentKind.SERVICE; else -> ComponentKind.ACTIVITY }
            val names = vm.repo.applicationComponents(targetProfile, app, catalog.revision, kind)
            val values = if (processes) names else names.map { "$app/$it" }
            if(accepts()) candidates = values
        } catch(t: CancellationException) { throw t }
        catch(t: Exception) { if(accepts()) { candidates = emptyList(); error = "无法读取组件，可手动填写" } }
    }
    val needle = SearchIndex.fold(query)
    val rawShown = rememberApplicationSearch(vm, catalog, needle, directoryActive, profile.selected)
    var showSystemApps by rememberSaveable(draft.key) { mutableStateOf(false) }
    var showSelectedOnly by rememberSaveable(draft.key) { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val shown = remember(rawShown, showSystemApps, showSelectedOnly, selected, app, packagesOnly, profile.selected) {
        filterAndSortApplications(
            rawShown,
            showSystemApps,
            hasSelection = if (packagesOnly) selected.isNotEmpty() else app.isNotBlank(),
            showSelectedOnly = showSelectedOnly,
        ) { entry ->
            val pkg = entry.application.packageName
            if (packagesOnly) profile.selectedKey(pkg, selected) in selected else app == pkg
        }
    }
    val browseList = rememberApplicationListState("", profile.selected?.key?.encoded)
    val searchList = rememberApplicationListState(needle, profile.selected?.key?.encoded)
    val candidateList = rememberApplicationListState("", profile.selected?.key?.encoded)
    SearchPage(if (packageField != null) "选择应用" else "选择应用 / 组件", query, { if (accepts()) query = it }, searchLabel = "搜索应用或包名", stationary = true, searchScrollOffset = {
        if (searchList.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchList.firstVisibleItemScrollOffset.toFloat()
    }, back = ::leave, actions = {
        ApplicationFilterMenu(
            showSystemApps = showSystemApps,
            onToggleSystemApps = { showSystemApps = it },
            enabled = accepts(),
            showSelectedOnly = showSelectedOnly,
            onToggleSelectedOnly = { showSelectedOnly = it },
            onSelectAll = if (!packagesOnly) null else {
                {
                    if (accepts() && profile.selected != null) {
                        var next = selected
                        shown.forEach { entry -> next = profile.toggle(entry.application.packageName, next, true) }
                        update(next.joinToString("\n"))
                    }
                }
            },
            onDeselectAll = if (!packagesOnly) null else {
                {
                    if (accepts() && profile.selected != null) {
                        var next = selected
                        shown.forEach { entry -> next = profile.toggle(entry.application.packageName, next, false) }
                        update(next.joinToString("\n"))
                    }
                }
            },
            onInvertSelection = if (!packagesOnly) null else {
                {
                    if (accepts() && profile.selected != null) {
                        var next = selected
                        shown.forEach { entry ->
                            val pkg = entry.application.packageName
                            val wasSelected = profile.selectedKey(pkg, next) in next
                            next = profile.toggle(pkg, next, !wasSelected)
                        }
                        update(next.joinToString("\n"))
                    }
                }
            },
            onImportPackages = if (!packagesOnly) null else { raw ->
                if (accepts()) {
                    val imported = raw.lines().map(String::trim).filter(String::isNotBlank)
                    if (imported.isNotEmpty()) {
                        update((selected + imported).distinct().joinToString("\n"))
                        vm.notice.value = "已导入 ${imported.size} 个包名"
                    }
                }
            },
            onExportPackages = if (!packagesOnly) null else { { text } },
            onNotice = { vm.notice.value = it },
        )
        TopBarIconButton(
            icon = AppSymbols.Ok,
            contentDescription = "确定选择",
            enabled = accepts() || applied,
            modifier = Modifier.testTag("application_service_picker_save"),
            onClick = ::save,
        )
    }, onSearchVisibility = { searchVisible = it }) { padding, searching ->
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
            LazyColumn(Modifier.fillMaxSize().padding(if (searching) PaddingValues(0.dp) else padding)
                .consumeWindowInsets(padding).imePadding(), state = if (searching) searchList else browseList,
                contentPadding = if (searching) searchResultPadding(padding) else PaddingValues(12.dp)) {
                item("profile") { PickerProfileChoice(profile, accepts()) }
                item("manual") {
                    fun inputActive() = accepts() && searchVisible == searching
                    CompositionLocalProvider(LocalHukoriContentActive provides
                        (LocalHukoriContentActive.current && inputActive())) {
                        FormFields(Modifier.formItemGap(6.dp)) {
                            EditorField(if (single) "组件（包名/类名）" else "目标（每行一个）", text, multiline = !single,
                                reference = true, referenceKey = "application-service-picker:$key:$searching",
                                referenceHistory = inputHistory, referenceActive = ::inputActive, change = ::update)
                        }
                    }
                }
                item("candidates") { HukoriReveal(!packagesOnly && app.isNotBlank(), scene = HukoriDisclosureScene.FormSection) {
                    FormBlocks {
                        HintText(app)
                        Box(Modifier.fillMaxWidth().height(240.dp)) {
                            HukoriFormSwap(candidates == null, animateHeight = false) { loading ->
                                if (loading) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) }
                                else LazyColumn(Modifier.fillMaxSize(), state = candidateList) {
                                    if (candidates.orEmpty().isEmpty()) item { HintText("没有可选组件，可手动填写") }
                                    items(candidates.orEmpty(), key = { it }) { value -> FormPreferences(outlined = false) { PreferenceSurface {
                                        if (single) RadioButtonPreference(title = value, selected = profile.selectedKey(value, selected) in selected, onClick = { if (accepts()) toggle(value, true) })
                                        else CheckboxPreference(title = value, checked = profile.selectedKey(value, selected) in selected, checkboxLocation = CheckboxLocation.End, onCheckedChange = { if (accepts()) toggle(value, it) })
                                    } } }
                                }
                            }
                        }
                    }
                } }
                item("loading") { HukoriReveal(apps == null, scene = HukoriDisclosureScene.DependentField) { Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) { InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) } } }
                if (apps != null) {
                    val visibleSelected = shown.count { entry ->
                        val pkg = entry.application.packageName
                        if (packagesOnly) profile.selectedKey(pkg, selected) in selected else app == pkg
                    }
                    item("count") {
                        ApplicationListCountHeader(selectedCount = visibleSelected, totalCount = shown.size)
                    }
                }
                items(shown, key = { it.application.packageName }) { entry ->
                    val pkg = entry.application.packageName
                    val label = entry.application.label
                    ApplicationSelectCardRow(
                        appName = label,
                        packageName = pkg,
                        selected = if (packagesOnly) profile.selectedKey(pkg, selected) in selected else app == pkg,
                        multi = packagesOnly,
                        modifier = Modifier.animateItem(),
                        onToggle = { checked ->
                            if (packagesOnly) toggle(pkg, checked)
                            else if (accepts()) app = pkg
                        },
                    )
                }
                item("error") { HukoriReveal(error.isNotBlank() || directoryError.isNotBlank(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error.ifEmpty { directoryError }, true) } }
            }
        }
        DiscardNodeDialog(discard && active, { if (!closing) discard = false }, ::close)
        RecoveryDialog(recovery != null && active, { recover(true) }, { recover(false) })
    }
}
