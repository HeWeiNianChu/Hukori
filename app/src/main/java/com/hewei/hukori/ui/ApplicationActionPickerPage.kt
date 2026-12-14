package com.hewei.hukori.ui

import com.hewei.hukori.ipc.ApplicationDirectoryWire.ComponentKind
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.data.CommandEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.store.SearchIndex
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.preference.CheckboxLocation
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.preference.RadioButtonPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

private fun isExcludingAppAction(provider: String, values: Map<String, JsonElement>): Boolean =
    provider == ApplicationActions.CLEAR_BACKGROUND ||
        (provider == DeviceAppControls.REMOVE_TASKS && (values["scope"] as? JsonPrimitive)?.contentOrNull == "ALL")

/** Keep the same selection fields for pre-navigation preparation and restored routes. */
internal fun applicationActionPickerDraft(fragment: NodeFragment, template: ScriptNode?, draftKey: String): RuleDefinition {
    val node = requireNotNull(fragment.node)
    val provider = template?.provider ?: node.provider
    val body = if (template == null) node else template.copy(boundParameters = requireNotNull(node.component).arguments)
    val allValues = SystemControls.values(body)
    val excluding = isExcludingAppAction(provider, allValues)
    val key = if (excluding) "excludedPackages"
        else ApplicationPackageTargets.packageKey(provider)
            ?: if (provider == ApplicationActions.FINISH_ACTIVITY) "packageName" else "packages"
    val setKey = if (excluding) "excludedApplicationSetIds" else "applicationSetIds"
    val original = allValues.filterKeys {
        it == key || provider != ApplicationActions.FINISH_ACTIVITY && it == setKey ||
            provider == ApplicationActions.FINISH_ACTIVITY && it == "activityClass"
    }
    return RuleDefinition(id = draftKey, automatic = false, hook = null,
        actions = listOf(ScriptNode(id = "selection", configuration = original)))
}

/** Child selection stays local until confirmation, then only updates the owning node draft. */
@Composable internal fun ApplicationActionPickerPage(vm: HukoriViewModel, edit: NodeEditSession, back: () -> Unit,
    open: (Route) -> Unit, template: ScriptNode? = null, preparedDraftKey: String? = null) {
    val draftKey = preparedDraftKey ?: rememberSaveable(edit.key) { "picker-v2:application-picker:" + java.util.UUID.randomUUID() }
    var loaded by remember(draftKey) {
        mutableStateOf(vm.applicationPickerDraftOpening.findRetained(draftKey) { vm.repo.edits.find(draftKey) })
    }
    var failure by remember(draftKey) { mutableStateOf("") }
    val opening = vm.applicationPickerDraftOpening
    val finished = opening.isFinished(draftKey)
    val active = LocalEntryActive.current && LocalHukoriContentActive.current
    if (finished && active) {
        LaunchedEffect(draftKey) { back() }
    }
    if (loaded == null) {
        LaunchedEffect(draftKey) {
            try {
                opening.open(key = draftKey, find = { vm.repo.edits.find(draftKey) }, acquire = {
                    vm.repo.edits.open(draftKey, applicationActionPickerDraft(edit.value, template, draftKey), false)
                }, release = { created ->
                    created.releaseUnpresentedPicker()
                    vm.repo.edits.retireClosed(draftKey)
                }) { created ->
                    loaded = created
                    true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = error.message ?: "无法打开应用选择草稿"
            }
        }
    }
    val draft = loaded
    if(draft == null) {
        HukoriPage("选择应用", back, fixedTitle = true) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                if(failure.isBlank()) InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) else HintText(failure, true)
            }
        }
        return
    }
    NodeInputScope(vm, edit) {
        ApplicationActionPickerContent(vm, edit, draft, back, { vm.repo.edits.retireClosed(draftKey) }, open, template)
    }
}

@Composable private fun ApplicationActionPickerContent(vm:HukoriViewModel,edit: NodeEditSession, draft: CommandEditSession, back: () -> Unit,
    retire: () -> Unit, open:(Route)->Unit, template: ScriptNode?) {
    val provider = template?.provider ?: requireNotNull(edit.value.node).provider
    val activity = provider == ApplicationActions.FINISH_ACTIVITY
    val parentAllValues = remember(edit.value, template) {
        val node = requireNotNull(edit.value.node)
        SystemControls.values(if (template == null) node else template.copy(boundParameters = requireNotNull(node.component).arguments))
    }
    val excluding = isExcludingAppAction(provider, parentAllValues)
    val key = if (excluding) "excludedPackages"
        else ApplicationPackageTargets.packageKey(provider) ?: if (activity) "packageName" else "packages"
    val setKey = if (excluding) "excludedApplicationSetIds" else "applicationSetIds"
    fun current(): Map<String, JsonElement> {
        val node = requireNotNull(edit.value.node)
        return SystemControls.values(if(template == null) node else template.copy(boundParameters = requireNotNull(node.component).arguments))
            .filterKeys { it == key || !activity && it == setKey || activity && it == "activityClass" }
    }
    val original = remember(draft.key) { (draft.recovery.value?.baseline ?: draft.baseline).actions.single().configuration }
    val working by draft.working.collectAsState()
    val recovery by draft.recovery.collectAsState()
    val values = working.actions.single().configuration
    val packages = (values[key] as? JsonPrimitive)?.content.orEmpty()
    val packageHistory=rememberSaveable(draft.key,key,saver=InputEditHistory.Saver) { InputEditHistory(packages) }
    var priorInputModel by remember(packageHistory) { mutableStateOf(packages) }
    SideEffect { if (priorInputModel != packages) { priorInputModel = packages; packageHistory.external(packages) } }
    val setIdsText = (values[setKey] as? JsonPrimitive)?.content.orEmpty()
    val className = (values["activityClass"] as? JsonPrimitive)?.content.orEmpty()
    val scope = rememberCoroutineScope()
    var discard by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var rejectedConfirmations by remember { mutableIntStateOf(0) }
    var componentError by remember { mutableStateOf("") }
    var alive by remember { mutableStateOf(true) }
    val closing = vm.applicationPickerDraftOpening.isChanging(draft.key) ||
        vm.applicationPickerDraftOpening.isClosing(draft.key) ||
        vm.applicationPickerDraftOpening.isFinished(draft.key)
    var applied by remember { mutableStateOf(false) }
    val pages = rememberApplicationPickerPages()
    val managerKey=rememberSaveable(edit.key) { "application-set-manager:${java.util.UUID.randomUUID()}" }
    val setSettings by vm.repo.applicationSets.collectAsState()
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val directoryActive = active && !closing && !applied && !draft.closed && !edit.closed && recovery == null
    val profile = rememberPickerProfile(vm)
    val catalog = rememberProfileCatalog(vm, profile, directoryActive, modules = !activity && pages.selectedIndex == 1)
    val apps = catalog.entries.takeIf { catalog.ready || it.isNotEmpty() }
    val directoryError = catalog.failure?.let { it.message ?: "应用目录读取失败" }.orEmpty()
    val componentTarget = remember(activity, packages) { if (activity) ApplicationReference.application(packages) else null }
    val targetProfile = componentTarget?.let { ref ->
        if (ref.profile == null) profile.scope?.owner else profile.scope?.profiles?.find { it.key == ref.profile }
    }
    val targetCatalog = if (activity && targetProfile != null && targetProfile != profile.selected)
        rememberProfileCatalog(vm, ApplicationPickerProfile(profile.scope, targetProfile) {}, directoryActive)
        else catalog
    var components by remember(packages, targetProfile, targetCatalog.revision) { mutableStateOf<List<String>?>(emptyList()) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun accepts() = alive && active && !closing && !applied && !draft.closed && recovery == null && !edit.closed
    fun selection() = draft.working.value.actions.single().configuration
    fun update(selected: Map<String, JsonElement>) {
        if(accepts()) draft.update(draft.working.value.copy(actions = listOf(draft.working.value.actions.single().copy(configuration = selected))))
    }
    fun setPackages(text: String) = update(selection() + (key to JsonPrimitive(text)))
    fun currentPackages() = (selection()[key] as? JsonPrimitive)?.content.orEmpty().lines().map(String::trim).filter(String::isNotEmpty).toSet()
    fun currentSetIds() = (selection()[setKey] as? JsonPrimitive)?.content.orEmpty().lines().map(String::trim).filter(String::isNotEmpty).toSet()
    fun setApplicationSetIds(ids:Collection<String>) = update(selection() + (setKey to JsonPrimitive(ids.distinct().joinToString("\n"))))
    fun setClass(text: String) = update(selection() + ("activityClass" to JsonPrimitive(text)))
    fun closeChild() {
        if(closing || !alive || !active) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                vm.applicationPickerDraftOpening.close(draft.key) { draft.discard(); retire() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val message = failure.message ?: "无法关闭选择草稿"
                if (alive) error = message else vm.notice.value = message
            }
        }
    }
    fun leave() { if(!closing && alive && active) { if(selection() != original && !applied) discard = true else closeChild() } }
    // This page owns a durable child even when unchanged; every back must retire it.
    LiveEditBackHandler(draft.working, { true }, enabled = !discard, busy = closing, onBack = ::leave)

    if (!active) {
        LaunchedEffect(Unit) { pages.cancelNavigation() }
    }
    if (activity && directoryActive) {
        LaunchedEffect(packages, targetProfile, targetCatalog.revision) {
            components = null; componentError = ""
            if(componentTarget == null) { components = emptyList(); return@LaunchedEffect }
            try {
                val selectedProfile = checkNotNull(targetProfile) { "所选资料暂不可用" }
                val rows = vm.repo.applicationComponents(selectedProfile, componentTarget.name, targetCatalog.revision, ComponentKind.ACTIVITY)
                if(accepts()) components = rows
            } catch(t: kotlinx.coroutines.CancellationException) { throw t }
            catch(_: Throwable) { if(accepts()) { components = emptyList(); componentError = "无法列出 Activity，可手动填写类名" } }
        }
    }
    fun save() {
        if(applied) { closeChild(); return }
        if(!accepts()) return
        try {
            check(current() == original) { "应用选择已在其他位置修改" }
            val selected = selection()
            val packages = (selected[key] as? JsonPrimitive)?.content.orEmpty()
            val setIdsText = (selected[setKey] as? JsonPrimitive)?.content.orEmpty()
            val className = (selected["activityClass"] as? JsonPrimitive)?.content.orEmpty()
            if(activity) {
                require(ApplicationReference.validApplication(packages) || InputReferences.mayDeferValidation(packages)) { "请输入有效包名" }
                require(ApplicationActions.validClass(className) || InputReferences.mayDeferValidation(className)) { "请选择或填写 Activity" }
            } else if(provider in ApplicationPackageTargets.providers) {
                ApplicationPackageTargets.validateSelection(provider, packages, setIdsText, excluding = excluding)
            } else {
                val setIds=ApplicationActions.setIds(setIdsText,deferred=true)
                ApplicationActions.packages(packages,deferred=true,allowEmpty=provider==ApplicationActions.CLEAR_BACKGROUND || setIds.isNotEmpty())
            }
            val fragment = edit.value; val node = requireNotNull(fragment.node)
            edit.update(fragment.copy(node = if(template == null) node.copy(configuration = node.configuration + selected,
                boundParameters = node.boundParameters - selected.keys)
                else node.copy(component = requireNotNull(node.component).copy(arguments = requireNotNull(node.component).arguments + selected),
                    boundParameters = node.boundParameters - selected.keys)))
            applied = true
            closeChild()
        } catch(t: Throwable) {
            error = t.message ?: "无法确认选择"
            rejectedConfirmations++
        }
    }
    fun recover(restore: Boolean) {
        if(!alive || !active || closing) return
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                vm.applicationPickerDraftOpening.change(draft.key) {
                    if (restore) draft.restoreRecovery() else draft.declineRecovery()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val message = failure.message ?: "无法恢复选择草稿"
                if (alive) error = message else vm.notice.value = message
            }
        }
    }
    val selected = remember(packages) { packages.lineSequence().map(String::trim).filter(String::isNotBlank).toSet() }
    val missingPackages = remember(activity, selected, catalog.rows, catalog.ready, profile) {
        if (activity || selected.isEmpty()) emptyList() else selected.filter { profile.missing(it, catalog.rows.byPackage.keys, catalog.ready) }
    }
    val selectedSetIds = remember(setIdsText) { setIdsText.lineSequence().map(String::trim).filter(String::isNotBlank).toSet() }
    val setChoices = remember(setSettings, activity) {
        if (activity) emptyList()
        else ApplicationSetCapabilities.builtins.map { it.id to it.name } + setSettings.sets.map { it.id to it.name }
    }
    val builtInCounts = catalog.rows.builtinCounts
    val setSummaries = remember(setSettings, builtInCounts, catalog.ready, directoryError, catalog.modulesReady, activity) {
        if (activity) emptyMap()
        else buildMap {
            ApplicationSetCapabilities.builtins.forEach { set ->
                val summary=when {
                    !catalog.ready || set.id == ApplicationSetCapabilities.XPOSED && !catalog.modulesReady -> "预设应用集"
                    directoryError.isNotBlank() -> "应用列表不可用"
                    else -> "预设应用集 / ${builtInCounts[set.id] ?: 0} 个应用"
                }
                put(set.id,summary)
            }
            setSettings.sets.forEach { put(it.id,"${it.packages.size} 个成员") }
        }
    }
    fun setSummary(id:String):String=setSummaries[id] ?: "应用集不存在，可重新选择"
    val tabs: @Composable () -> Unit = {
        if(!activity) HukoriSegmentedTabRow(
            labels = listOf("应用", "应用集"),
            selected = pages.selectedIndex,
            onSelect = { if (accepts()) pages.selectPage(it) },
            height = 46.dp,
            enlargedLabels = true,
            modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
            tagPrefix = "app_action_picker_tabs",
        )
    }
    // The manual fields belong to the draft, not the query result. Keep their
    // composition independent when only the application filter changes.
    val manualInput: @Composable (Boolean, Boolean) -> Unit = { searching, showSets ->
        fun inputActive() = active && pages.current === pages.layout(searching) &&
            (activity || pages.layout(searching).currentPage == if (showSets) 1 else 0)
        CompositionLocalProvider(LocalHukoriContentActive provides (LocalHukoriContentActive.current && inputActive())) {
            FormFields(Modifier.formItemGap(6.dp)) {
                EditorField(if (activity) "应用包名" else "应用包名 / 每行一个", packages, !activity,
                    reference = true, referenceKey = "application-picker:$key:$searching:$showSets",
                    referenceHistory = packageHistory, referenceActive = ::inputActive) { setPackages(it) }
                if (activity) EditorField("Activity 类名", className) { setClass(it) }
            }
        }
    }
    var showSystemApps by rememberSaveable(draft.key) { mutableStateOf(false) }
    var showSelectedOnly by rememberSaveable(draft.key) { mutableStateOf(false) }
    var manualDialogOpen by rememberSaveable(draft.key) { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    // Result providers change with the query. Keep unchanged preference content
    // and selection callbacks in the draft's composition instead of that provider.
    val selectionRowContour = Modifier.formPreferenceInteraction(PreferenceContainer.TRANSPARENT)
    val applicationRow: @Composable (String, String, Modifier) -> Unit = { label, pkg, rowModifier ->
        val target = profile.selectedKey(pkg, selected)
        ApplicationSelectCardRow(
            appName = label,
            packageName = pkg,
            selected = target in selected,
            multi = !activity,
            modifier = rowModifier,
            onToggle = { checked ->
                if (activity) {
                    update(selection() + mapOf(key to JsonPrimitive(profile.key(pkg)), "activityClass" to JsonPrimitive("")))
                } else {
                    setPackages(profile.toggle(pkg, currentPackages(), checked).joinToString("\n"))
                }
            },
        )
    }
    val applicationSetRow: @Composable (String, String, Modifier) -> Unit = { id, name, rowModifier ->
        val choice = if (ApplicationSetCapabilities.isBuiltin(id)) profile.selectedKey(id, selectedSetIds) else id
        val customSet = remember(id, setSettings) { setSettings.find(id) }
        Card(rowModifier.fillMaxWidth().padding(bottom = 12.dp)) {
            CheckboxPreference(
                title = name,
                summary = setSummary(id),
                checked = choice in selectedSetIds,
                checkboxLocation = CheckboxLocation.End,
                startAction = {
                    if (ApplicationSetCapabilities.isBuiltin(id)) {
                        Box(Modifier.padding(end = 10.dp), contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = builtinApplicationSetIcon(id),
                                contentDescription = null,
                                tint = MiuixTheme.colorScheme.primary,
                                modifier = Modifier.size(28.dp),
                            )
                        }
                    } else {
                        AppIconPreviewStrip(
                            packageNames = customSet?.packages.orEmpty(),
                            modifier = Modifier.padding(end = 10.dp),
                        )
                    }
                },
                onCheckedChange = { checked ->
                    setApplicationSetIds(
                        if (ApplicationSetCapabilities.isBuiltin(id)) profile.toggle(id, currentSetIds(), checked)
                        else if (checked) currentSetIds() + choice else currentSetIds() - choice
                    )
                },
            )
        }
    }
    var currentVisibleEntries by remember { mutableStateOf<List<com.hewei.hukori.data.ApplicationCatalogEntry>>(emptyList()) }
    var manualDraft by remember { mutableStateOf("") }
    val topBarScroll = MiuixScrollBehavior()
    LaunchedEffect(pages.selectedIndex, activity) {
        topBarScroll.state.overscrollOffset = 0f
    }
    ApplicationActionPickerSearch(
        title = if (activity) "选择应用 / Activity" else if (excluding) "排除应用" else "选择应用",
        sessionKey = edit.key, profileKey = profile.selected?.key?.encoded, pages = pages,
        activity = activity, rejectedConfirmations = rejectedConfirmations, topBarScroll = topBarScroll, accepts = ::accepts, back = ::leave, actions = {
            if (activity || pages.selectedIndex == 0) {
                ApplicationFilterMenu(
                    showSystemApps = showSystemApps,
                    onToggleSystemApps = { showSystemApps = it },
                    enabled = accepts(),
                    showSelectedOnly = showSelectedOnly,
                    onToggleSelectedOnly = { showSelectedOnly = it },
                    onSelectAll = if (activity) null else {
                        {
                            if (accepts()) {
                                var next = currentPackages()
                                currentVisibleEntries.forEach { entry -> next = profile.toggle(entry.application.packageName, next, true) }
                                setPackages(next.joinToString("\n"))
                            }
                        }
                    },
                    onDeselectAll = if (activity) null else {
                        {
                            if (accepts()) {
                                var next = currentPackages()
                                currentVisibleEntries.forEach { entry -> next = profile.toggle(entry.application.packageName, next, false) }
                                setPackages(next.joinToString("\n"))
                            }
                        }
                    },
                    onInvertSelection = if (activity) null else {
                        {
                            if (accepts()) {
                                var next = currentPackages()
                                currentVisibleEntries.forEach { entry ->
                                    val pkg = entry.application.packageName
                                    val wasSelected = profile.selectedKey(pkg, next) in next
                                    next = profile.toggle(pkg, next, !wasSelected)
                                }
                                setPackages(next.joinToString("\n"))
                            }
                        }
                    },
                    onManualInput = if (activity) null else {
                        {
                            if (accepts()) {
                                manualDraft = packages
                                manualDialogOpen = true
                            }
                        }
                    },
                    onImportPackages = if (activity) null else { raw ->
                        if (accepts()) {
                            val imported = raw.lines().map(String::trim).filter(String::isNotBlank)
                            if (imported.isNotEmpty()) {
                                setPackages((currentPackages() + imported).joinToString("\n"))
                                vm.notice.value = "已导入 ${imported.size} 个包名"
                            }
                        }
                    },
                    onExportPackages = if (activity) null else { { currentPackages().joinToString("\n") } },
                    onNotice = { vm.notice.value = it },
                )
            }
            if (!activity) {
                TopBarIconButton(
                    icon = AppSymbols.Apps,
                    contentDescription = "管理应用集",
                    enabled = accepts(),
                    modifier = Modifier.testTag("application_set_manage"),
                    onClick = { if (accepts()) open(Route.ApplicationSetManager(managerKey)) },
                )
            }
            TopBarIconButton(
                icon = AppSymbols.Ok,
                contentDescription = "确定选择",
                enabled = accepts() || applied,
                modifier = Modifier.testTag("application_action_picker_save"),
                onClick = ::save,
            )
        }, tabs = tabs) { padding, searching, needle, applicationList, applicationSetsList ->
        // The pager does not need the query. Only its leaf list observes changing
        // filter text and list ownership, so typing does not invalidate the pager.
        val refreshTopPadding = if (searching) 0.dp else padding.calculateTopPadding()
        val pickerList: @Composable (Boolean, Modifier, PaddingValues) -> Unit = { showSets, listModifier, listPadding ->
            val currentNeedle = needle()
            val rawPageEntries = if (showSets) emptyList() else
                if (currentNeedle.isEmpty() && !showSystemApps && !showSelectedOnly) catalog.rows.userEntries
                else rememberApplicationSearch(vm, catalog, currentNeedle, directoryActive, profile.selected)
            val pageEntries = remember(rawPageEntries, showSystemApps, showSelectedOnly, selected, profile.selected) {
                if (currentNeedle.isEmpty() && !showSystemApps && !showSelectedOnly) rawPageEntries
                else filterAndSortApplications(
                    rawPageEntries,
                    showSystemApps,
                    hasSelection = selected.isNotEmpty(),
                    showSelectedOnly = showSelectedOnly,
                ) { entry ->
                    profile.selectedKey(entry.application.packageName, selected) in selected
                }
            }
            if (!showSets) {
                SideEffect { currentVisibleEntries = pageEntries }
            }
            val visibleSelected = remember(pageEntries, selected, profile) {
                if (selected.isEmpty()) 0
                else pageEntries.count { profile.selectedKey(it.application.packageName, selected) in selected }
            }
            val hiddenSystemSelected = remember(catalog.entries, showSystemApps, showSelectedOnly, selected, profile, currentNeedle) {
                if (showSystemApps || showSelectedOnly || selected.isEmpty()) 0
                else catalog.entries.count {
                    it.application.isSystem &&
                        profile.selectedKey(it.application.packageName, selected) in selected &&
                        (currentNeedle.isEmpty() || it.searchKey.contains(currentNeedle))
                }
            }
            val pageSetChoices = remember(setChoices, selectedSetIds, setSummaries, currentNeedle, showSets) {
                if (!showSets) emptyList() else if (currentNeedle.isEmpty()) setChoices else setChoices.filter { (id, name) ->
                    id in selectedSetIds || SearchIndex.fold("$name $id ${setSummaries[id].orEmpty()}").contains(currentNeedle)
                }
            }
            val onOverscroll: (Float) -> Unit = remember(topBarScroll.state, showSets, activity, pages) {
                { offset ->
                    if (activity || (pages.selectedIndex == 1) == showSets) {
                        topBarScroll.state.overscrollOffset = offset
                    }
                }
            }
            ApplicationRefreshContainer(
                isRefreshing = refreshing,
                onRefresh = {
                    if (accepts() && !refreshing) {
                        refreshing = true
                        scope.launch {
                            try {
                                refreshApplicationCatalog(vm, showSets)
                            } finally {
                                refreshing = false
                            }
                        }
                    }
                },
                topPadding = refreshTopPadding,
            ) {
                LazyColumn(
                    modifier = listModifier
                        .scrollEndHaptic()
                        .overScrollVertical(onOffsetChanged = onOverscroll)
                        .nestedScroll(topBarScroll.nestedScrollConnection),
                    state = if (showSets) applicationSetsList() else applicationList(),
                    overscrollEffect = null,
                    contentPadding = listPadding,
                ) {
                    // A rejected confirmation must remain visible above the potentially long directory.
                    item("error") {
                        HukoriReveal(error.isNotEmpty() || directoryError.isNotEmpty(),
                            scene = HukoriDisclosureScene.ValidationMessage, modifier = Modifier.formItemGap(12.dp)) {
                            HintText(error.ifBlank { directoryError }, true)
                        }
                    }
                    if ((profile.scope?.profiles?.size ?: 0) > 1) {
                        item("profile") { PickerProfileChoice(profile, accepts()) }
                    }
                    if (activity) {
                        item("manual") { manualInput(searching, showSets) }
                    }
                    if (activity) {
                        item("components-loading") { HukoriReveal(components == null, scene = HukoriDisclosureScene.DependentField) {
                            Box(Modifier.fillMaxWidth().height(120.dp), contentAlignment = Alignment.Center) { InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) }
                        } }
                        items(components.orEmpty(), key = { "activity:$it" }) { name ->
                            RadioButtonPreference(
                                modifier = Modifier.animateItem().formPreferenceInteraction(PreferenceContainer.TRANSPARENT),
                                title = name,
                                selected = name == ApplicationActions.componentClass(componentTarget?.name.orEmpty(), className),
                                onClick = { setClass(name) },
                            )
                        }
                        item("component-error") { HukoriReveal(componentError.isNotEmpty(),
                            scene = HukoriDisclosureScene.ValidationMessage, modifier = Modifier.formItemGap(12.dp)) {
                            HintText(componentError, true)
                        } }
                    }
                    if (showSets) {
                        items(pageSetChoices, key = { "set:${it.first}" }, contentType = { "application-set" }) { (id, name) ->
                            applicationSetRow(id, name, Modifier.animateItem())
                        }
                        val missingSetIds = selectedSetIds.filter { chosen -> setChoices.none { it.first == chosen.substringBefore('@') } || '@' in chosen && profile.unavailable(chosen) }
                        items(missingSetIds, key = { "missing-set:$it" }) { id ->
                            Card(Modifier.animateItem().fillMaxWidth().padding(bottom = 12.dp)) {
                                CheckboxPreference(
                                    title = id,
                                    summary = if (profile.unavailable(id)) "所属资料暂不可用" else "应用集不存在",
                                    checked = true,
                                    checkboxLocation = CheckboxLocation.End,
                                    onCheckedChange = { setApplicationSetIds(currentSetIds() - id) },
                                )
                            }
                        }
                        item("application-set-empty") { HukoriReveal(currentNeedle.isNotEmpty() && pageSetChoices.isEmpty(), scene = HukoriDisclosureScene.DependentField) { HintText("没有匹配的应用集") } }
                    } else {
                        item("apps-loading") {
                            HukoriReveal(apps == null, scene = HukoriDisclosureScene.DependentField) {
                                Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) { InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) }
                            }
                        }
                        if (!activity) items(missingPackages, key = { "missing-package:$it" }) { target ->
                            ApplicationSelectCardRow(
                                appName = target,
                                packageName = target,
                                summary = if (profile.unavailable(target)) "所属资料暂不可用" else "当前未安装",
                                selected = true,
                                multi = true,
                                missing = true,
                                modifier = Modifier.animateItem(),
                                onToggle = { setPackages((currentPackages() - target).joinToString("\n")) },
                            )
                        }
                        if (apps != null) {
                            item("count") {
                                ApplicationListCountHeader(
                                    selectedCount = visibleSelected,
                                    totalCount = pageEntries.size,
                                    hiddenSystemSelectedCount = hiddenSystemSelected,
                                )
                            }
                        }
                        items(pageEntries, key = { it.application.packageName }, contentType = { "application" }) { entry ->
                            applicationRow(entry.application.label, entry.application.packageName, Modifier.animateItem())
                        }
                        item("empty") {
                            HukoriReveal(apps != null && pageEntries.isEmpty(), scene = HukoriDisclosureScene.DependentField) {
                                HintText(if (showSelectedOnly) "当前没有已选中的应用" else "没有匹配的应用")
                            }
                        }
                    }
                }
            }
        }
        val layoutDirection = LocalLayoutDirection.current
        val pageContentPadding = remember(padding, layoutDirection, activity) {
            PaddingValues(
                start = padding.calculateStartPadding(layoutDirection) + 12.dp,
                end = padding.calculateEndPadding(layoutDirection) + 12.dp,
                top = padding.calculateTopPadding() + if (activity) 12.dp else 4.dp,
                bottom = padding.calculateBottomPadding() + 12.dp,
            )
        }
        if(activity) {
            pickerList(false, Modifier.fillMaxSize().consumeWindowInsets(padding).imePadding(),
                if(searching) searchResultPadding(padding) else pageContentPadding)
        } else Column(Modifier.fillMaxSize().padding(if(searching) padding else PaddingValues(0.dp))) {
            if(searching) tabs()
            HorizontalPager(state=pages.layout(searching), flingBehavior=rememberApplicationPickerFlingBehavior(pages.layout(searching)),
                modifier=Modifier.weight(1f).consumeWindowInsets(padding),
                userScrollEnabled=active&&!closing&&!applied&&LocalHukoriContentActive.current,overscrollEffect=null,key={it}) { page ->
                pickerList(page == 1,
                    Modifier.fillMaxSize().imePadding().testTag(if (apps == null) "application_list_loading" else "application_list_ready"),
                    if(searching) PaddingValues(12.dp) else pageContentPadding)
            }
        }
        if (!activity) {
            FormOverlayDialog(
                show = manualDialogOpen && active,
                title = "手动输入包名",
                onDismissRequest = { manualDialogOpen = false },
                scrollHeader = true,
            ) {
                FormDialogBody(
                    actions = {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            top.yukonga.miuix.kmp.basic.TextButton(
                                text = "取消",
                                onClick = { manualDialogOpen = false },
                                modifier = Modifier.weight(1f),
                            )
                            top.yukonga.miuix.kmp.basic.TextButton(
                                text = "确定",
                                onClick = {
                                    if (accepts()) setPackages(manualDraft)
                                    manualDialogOpen = false
                                },
                                modifier = Modifier.weight(1f),
                                colors = top.yukonga.miuix.kmp.basic.ButtonDefaults.textButtonColorsPrimary(),
                            )
                        }
                    },
                ) {
                    FormFields {
                        EditorField(
                            "应用包名 / 每行一个",
                            manualDraft,
                            true,
                            reference = true,
                            referenceKey = "application-picker:$key:manual",
                            referenceHistory = packageHistory,
                            referenceActive = { accepts() && manualDialogOpen },
                        ) { if (accepts() && manualDialogOpen) manualDraft = it }
                    }
                }
            }
        }
        DiscardNodeDialog(discard && active, { if(!closing) discard = false }, ::closeChild)
        RecoveryDialog(recovery != null && active, { recover(true) }, { recover(false) })
    }
}

/** Query changes must not recompose the draft owner or replace the covered browse body.
 * Query and scroll states outlive either animated search surface. */
@Composable
private fun ApplicationActionPickerSearch(
    title: String,
    sessionKey: String,
    profileKey: String?,
    pages: ApplicationPickerPages,
    activity: Boolean,
    rejectedConfirmations: Int,
    topBarScroll: ScrollBehavior,
    accepts: () -> Boolean,
    back: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
    tabs: @Composable () -> Unit,
    content: @Composable (PaddingValues, Boolean, () -> String, () -> LazyListState, () -> LazyListState) -> Unit,
) {
    val query = rememberSaveable(sessionKey) { mutableStateOf("") }
    // Defer the read to search content; the owner and covered browse tree stay unchanged.
    val needle = remember(query) { derivedStateOf { SearchIndex.fold(query.value) } }
    val searchLists = rememberActionSearchLists(profileKey)
    val searchSetsLists = rememberActionSearchLists(profileKey)
    val contentScrolled by remember(pages, activity, searchLists, searchSetsLists) {
        derivedStateOf {
            val list = if (pages.selectedIndex == 1 && !activity) searchSetsLists.list else searchLists.list
            list.canScrollBackward
        }
    }
    if (rejectedConfirmations > 0) {
        LaunchedEffect(rejectedConfirmations) {
            val list = if (pages.selectedIndex == 1 && !activity) searchSetsLists.list else searchLists.list
            list.requestScrollToItem(0)
        }
    }
    SearchPage(
        title = title,
        query = { query.value },
        onQueryChange = { value ->
            if (accepts()) {
                val previous = needle.value
                val next = SearchIndex.fold(value)
                if (next != previous) {
                    searchLists.prepareQuery(previous, next)
                    searchSetsLists.prepareQuery(previous, next)
                }
                query.value = value
            }
        },
        searchLabel = "搜索应用或包名",
        stationary = true,
        scrollBehavior = topBarScroll,
        isContentScrolled = contentScrolled,
        contentOwnsScrollConnection = true,
        searchScrollOffset = {
            val lists = if (pages.selectedIndex == 1 && !activity) searchSetsLists else searchLists
            val list = lists.forQuery(needle.value)
            if (list.firstVisibleItemIndex > 0) Float.MAX_VALUE else list.firstVisibleItemScrollOffset.toFloat()
        },
        back = back,
        actions = actions,
        extra = tabs,
        onSearchVisibility = pages::searchVisibility,
    ) { padding, searching ->
        content(padding, searching, { needle.value },
            { searchLists.forQuery(needle.value) }, { searchSetsLists.forQuery(needle.value) })
    }
}

/** Full results and the current filtered query reuse one LazyListState so query edits do not
 * discard row subcomposition slots, while preserving the full-list anchor across searches and recreation. */
@Stable
private class ActionSearchLists(
    val list: LazyListState,
    private val savedFullIndex: MutableIntState,
    private val savedFullOffset: MutableIntState,
) {
    fun forQuery(@Suppress("UNUSED_PARAMETER") query: String): LazyListState = list

    // Save the full-list scroll anchor when leaving an empty query, reset each changed non-empty
    // query to its first match, and restore the saved full-list anchor when clearing back to empty.
    fun prepareQuery(previous: String, next: String) {
        if (previous.isBlank() && next.isNotBlank()) {
            savedFullIndex.intValue = list.firstVisibleItemIndex
            savedFullOffset.intValue = list.firstVisibleItemScrollOffset
            list.requestScrollToItem(0)
        } else if (next.isNotBlank()) {
            list.requestScrollToItem(0)
        } else if (previous.isNotBlank()) {
            list.requestScrollToItem(savedFullIndex.intValue, savedFullOffset.intValue)
        }
    }
}

@Composable
private fun rememberActionSearchLists(profileKey: String?): ActionSearchLists = key(profileKey) {
    val list = rememberLazyListState()
    val savedFullIndex = rememberSaveable { mutableIntStateOf(0) }
    val savedFullOffset = rememberSaveable { mutableIntStateOf(0) }
    remember(list, savedFullIndex, savedFullOffset) { ActionSearchLists(list, savedFullIndex, savedFullOffset) }
}
