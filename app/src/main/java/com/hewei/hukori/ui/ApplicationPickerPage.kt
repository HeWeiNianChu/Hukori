package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.ui.Alignment
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.store.SearchIndex
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.CheckboxLocation
import top.yukonga.miuix.kmp.preference.CheckboxPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

internal val LocalNodeEditKey = staticCompositionLocalOf { "" }
internal val LocalOpenApplicationPicker = staticCompositionLocalOf<(String) -> Unit> { {} }
internal val LocalOpenApplicationSetManager = staticCompositionLocalOf<(String) -> Unit> { {} }
internal val LocalOpenApplicationFieldPicker = staticCompositionLocalOf<(String,String,Boolean) -> Unit> { { _,_,_-> } }

/** Only these providers use the multi-target action picker and its local selection draft. */
internal fun applicationActionPickerTemplate(vm: HukoriViewModel, edit: com.hewei.hukori.data.NodeEditSession): ScriptNode? =
    edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf {
        it.provider in ApplicationPackageTargets.providers || it.provider in ApplicationActions.providers
    }

internal fun canPrepareApplicationActionPicker(vm: HukoriViewModel, edit: com.hewei.hukori.data.NodeEditSession): Boolean =
    edit.value.node?.provider in ApplicationPackageTargets.providers ||
        edit.value.node?.provider in ApplicationActions.providers || applicationActionPickerTemplate(vm, edit) != null

@Composable internal fun ApplicationPickerPage(vm: HukoriViewModel, key: String, back: () -> Unit, open: (Route) -> Unit = {},
    preparedDraftKey: String? = null) {
    val edit = vm.repo.edits.nodeEdit(key)
    if(edit == null) { LaunchedEffect(key) { back() }; return }
    val vpnTemplate = builtinFilteredTriggerTemplate(edit.value, edit.value.component?.let(vm.repo::cachedCapability))?.takeIf { it.provider == StateTriggers.VPN }
    if (edit.value.trigger?.spec?.provider == StateTriggers.VPN || vpnTemplate != null) {
        fun currentSpec(): TriggerSpec = builtinFilteredTriggerTemplate(edit.value, edit.value.component?.let(vm.repo::cachedCapability))
            ?: requireNotNull(edit.value.trigger).spec
        SingleApplicationPickerPage(vm, edit, back, title = "VPN 应用", allowEmpty = true,
            packageValue = { StateTriggers.text(currentSpec(), "packageName") }, applyPackage = { selected ->
                val value = edit.value
                val trigger = requireNotNull(value.trigger)
                val spec = currentSpec()
                edit.update(value.copy(trigger = trigger.copy(component = null,
                    spec = spec.copy(configuration = spec.configuration + ("packageName" to JsonPrimitive(selected))))))
            })
        return
    }
    val appInfoTemplate=edit.value.component?.let(vm.repo::cachedCapability)?.takeIf { it.script?.provider == AppInfoAction.PROVIDER }
    if(edit.value.node?.provider == AppInfoAction.PROVIDER || appInfoTemplate != null) { AppInfoApplicationPickerPage(vm,edit,back,appInfoTemplate);return }
    val targetTemplate=edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf { it.provider in ApplicationPackageTargets.providers }
    if(edit.value.node?.provider in ApplicationPackageTargets.providers || targetTemplate!=null) {
        ApplicationActionPickerPage(vm,edit,back,open,targetTemplate,preparedDraftKey);return
    }
    val shortcutTemplate=edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf { it.provider in ShortcutCapabilities.providers }
    if(edit.value.node?.provider in ShortcutCapabilities.providers || shortcutTemplate!=null) { ShortcutPickerPage(vm,edit,shortcutTemplate,back);return }
    val applicationTemplate=edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf { it.provider in ApplicationCapabilities.providers }
    if(edit.value.node?.provider in ApplicationCapabilities.providers || applicationTemplate!=null) { ApplicationCapabilityPickerPage(vm,edit,back,applicationTemplate);return }
    val wifiTemplate = edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf { it.provider == SystemStateCapabilities.CONNECT }
    if(edit.value.node?.provider == SystemStateCapabilities.CONNECT || wifiTemplate != null) { SavedWifiPickerPage(vm, edit, back, wifiTemplate); return }
    val screenshotTemplate=edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf { it.provider==ScreenshotAction.PROVIDER }
    if(edit.value.node?.provider==ScreenshotAction.PROVIDER || screenshotTemplate!=null) { ScreenshotApplicationPickerPage(vm,edit,back,screenshotTemplate);return }
    val deviceTemplate = edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf { it.provider in DeviceAppControls.providers }
    val deviceProvider = deviceTemplate?.provider ?: edit.value.node?.provider
    if (deviceProvider == DeviceAppControls.VPN) {
        SingleApplicationPickerPage(vm, edit, back, deviceTemplate, "VPN 应用", allowEmpty = true); return
    }
    if (deviceProvider in DeviceAppControls.packageConditions) {
        SingleApplicationPickerPage(vm, edit, back, deviceTemplate, "选择应用"); return
    }
    if (deviceProvider in DeviceAppControls.packageChanges || deviceProvider == DeviceAppControls.REMOVE_TASKS) {
        val body = collectionBody(requireNotNull(edit.value.node), vm)
        val values = SystemControls.values(body) + body.component?.arguments.orEmpty()
        val field = requireNotNull(DeviceAppControls.targetField(requireNotNull(deviceProvider), values["scope"] == JsonPrimitive("ALL")))
        ApplicationServicePickerPage(vm, edit, back, field); return
    }
    val serviceTemplate=edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf { it.provider in ApplicationServices.providers }
    if(edit.value.node?.provider in ApplicationServices.providers || serviceTemplate!=null) { ApplicationServicePickerPage(vm,edit,back);return }
    val actionTemplate=edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf { it.provider in ApplicationActions.providers }
    if(edit.value.node?.provider in ApplicationActions.providers || actionTemplate!=null) { ApplicationActionPickerPage(vm,edit,back,open,actionTemplate,preparedDraftKey);return }
    val mediaTemplate=edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf { it.provider==DeviceInteractions.MEDIA }
    if(edit.value.node?.provider==DeviceInteractions.MEDIA || mediaTemplate!=null) { SingleApplicationPickerPage(vm,edit,back,mediaTemplate,"媒体应用",scoped = true);return }
    val stateTemplate=edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf { it.provider==StateConditions.APP || it.provider in SystemStateCapabilities.applications }
    if(edit.value.node?.provider==StateConditions.APP || edit.value.node?.provider in SystemStateCapabilities.applications || stateTemplate!=null) { SingleApplicationPickerPage(vm,edit,back,stateTemplate,"选择应用");return }
    val sensorTemplate=edit.value.component?.let(vm.repo::cachedCapability)?.script?.takeIf { it.provider in SensorCapabilities.providers }
    if(edit.value.node?.provider in SensorCapabilities.providers || sensorTemplate!=null) { SensorApplicationPickerPage(vm,edit,back,sensorTemplate);return }
    TriggerApplicationPickerPage(vm, edit, back, open)
}

@Composable private fun TriggerApplicationPickerPage(vm: HukoriViewModel, edit: com.hewei.hukori.data.NodeEditSession,
    back: () -> Unit, open: (Route) -> Unit) {
    val referenceTemplate = remember(edit.key) {
        builtinApplicationTriggerTemplate(edit.value, edit.value.component?.let(vm.repo::cachedCapability))
    }
    val draftKey = rememberSaveable(edit.key) { "picker-v2:trigger-app-picker:${java.util.UUID.randomUUID()}" }
    var draft by remember(draftKey) { mutableStateOf<com.hewei.hukori.data.CommandEditSession?>(null) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(draftKey) {
        val owner = currentCoroutineContext()
        withContext(NonCancellable) {
            try {
                val initial = RuleDefinition(id = draftKey, automatic = true, hook = null,
                    triggers = listOf(TriggerInstance(id = "selection", spec = referenceTemplate ?: requireNotNull(edit.value.trigger).spec)))
                val opened = withContext(Dispatchers.IO) { vm.repo.edits.open(draftKey, initial, false) }
                if (owner.isActive) draft = opened else { opened.discard(); vm.repo.edits.retireClosed(draftKey) }
            } catch (failure: Exception) { if (owner.isActive) error = failure.message ?: "无法打开选择草稿" }
        }
    }
    val session = draft
    if (session == null) {
        HukoriPage("监听应用", back, fixedTitle = true) { padding ->
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                if (error.isBlank()) InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) else HintText(error, true)
            }
        }
    } else TriggerApplicationPickerContent(vm, edit, session, back, open, referenceTemplate)
}

@Composable private fun TriggerApplicationPickerContent(vm: HukoriViewModel, edit: com.hewei.hukori.data.NodeEditSession,
    draft: com.hewei.hukori.data.CommandEditSession, back: () -> Unit, open: (Route) -> Unit, referenceTemplate: TriggerSpec?) {
    val original = remember(draft.key) { (draft.recovery.value?.baseline ?: draft.baseline).triggerInstances().single().spec }
    val working by draft.working.collectAsState()
    val recovery by draft.recovery.collectAsState()
    val selectionSpec = working.triggerInstances().single().spec
    val selection = remember(selectionSpec) { ApplicationTargetSelection.from(selectionSpec) }
    val match = selectionSpec.textMatchers["packageName"] ?: TextMatchSpec(mode = TextMatchMode.EXACT)
    var query by rememberSaveable(draft.key) { mutableStateOf("") }
    var manual by rememberSaveable(draft.key) { mutableStateOf("") }
    var mode by rememberSaveable(draft.key) { mutableStateOf(if (original.textMatchers["packageName"]?.patterns?.any(String::isNotBlank) == true) "MATCH" else "SELECT") }
    var error by remember { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var alive by remember { mutableStateOf(true) }
    var applied by remember { mutableStateOf(false) }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current && !edit.closed)
    val scope = rememberCoroutineScope()
    val pages = rememberApplicationPickerPages()
    val managerKey = rememberSaveable(draft.key) { "application-set-manager:${java.util.UUID.randomUUID()}" }
    val settings by vm.repo.applicationSets.collectAsState()
    val directoryActive = active && !busy && !applied && !draft.closed && recovery == null
    val profile = rememberPickerProfile(vm)
    val catalog = rememberProfileCatalog(vm, profile, directoryActive, mode == "SELECT" && pages.selectedIndex == 1)
    val apps = catalog.entries.takeIf { catalog.ready || it.isNotEmpty() }
    DisposableEffect(Unit) { onDispose { alive = false } }
    LaunchedEffect(active) { if (!active) pages.cancelNavigation() }
    fun accepts() = active && alive && !busy && !applied && !draft.closed && recovery == null
    fun update(spec: TriggerSpec) {
        if (accepts()) draft.update(draft.working.value.copy(triggers = listOf(TriggerInstance(id = "selection", spec = spec))))
    }
    fun currentDraftSpec() = draft.working.value.triggerInstances().single().spec
    fun currentTargets() = ApplicationTargetSelection.from(currentDraftSpec())
    fun targets(packages: Set<String>? = null, ids: Set<String>? = null) {
        val source = currentDraftSpec()
        val latest = ApplicationTargetSelection.from(source)
        update(source.copy(configuration = source.configuration + mapOf(
            "apps" to JsonArray((packages ?: latest.packages).map(::JsonPrimitive)),
            ApplicationTargetSelection.SET_IDS to JsonArray((ids ?: latest.setIds).map(::JsonPrimitive)))))
    }
    fun currentSpec(): TriggerSpec {
        // Input and back/save may arrive in one main-thread turn, before recomposition.
        val source = currentDraftSpec()
        val latest = ApplicationTargetSelection.from(source)
        val currentMatch = source.textMatchers["packageName"] ?: TextMatchSpec(mode = TextMatchMode.EXACT)
        val next = if (mode == "MATCH") source.copy(configuration = source.configuration - "apps" - ApplicationTargetSelection.SET_IDS,
            textMatchers = source.textMatchers + ("packageName" to currentMatch))
        else source.copy(textMatchers = source.textMatchers - "packageName")
        return if (mode == "SELECT" && latest == ApplicationTargetSelection.from(original) && "packageName" !in original.textMatchers) original else next
    }
    fun closeChild() {
        if (!active || !alive || busy) return
        busy = true
        scope.launch {
            try {
                withContext(NonCancellable) { draft.discard(); vm.repo.edits.retireClosed(draft.key) }
                if (active && alive) back()
            } catch (failure: Exception) { if (alive) error = failure.message ?: "无法关闭选择草稿" }
            finally { if (alive) busy = false }
        }
    }
    fun leave() { if (!active || busy) return; if (!applied && currentSpec() != original) discard = true else closeChild() }
    TransientBackHandler(active && !discard && !busy, ::leave)
    fun save() {
        if (applied) { closeChild(); return }
        if (!accepts()) return
        try {
            val current = builtinApplicationTriggerTemplate(edit.value, edit.value.component?.let(vm.repo::cachedCapability))
                ?: requireNotNull(edit.value.trigger).spec
            check(current == original) { "监听应用已在其他位置修改" }
            val next = currentSpec()
            ApplicationTargetSelection.validate(next)
            val latest = ApplicationTargetSelection.from(next)
            require(mode == "MATCH" || latest.packages.size <= 128 && latest.packages.all(ApplicationReference::validApplication)) { "包名选择无效或超过 128 个" }
            TriggerTextMatching.validate(next)
            // A no-op retains the pinned reference; confirming edited targets materializes
            // the resolved trigger only into the parent draft, never into the published rule.
            if (referenceTemplate == null || next != original) {
                val trigger = requireNotNull(edit.value.trigger)
                edit.update(edit.value.copy(trigger = trigger.copy(spec = next,
                    component = if (referenceTemplate != null) null else trigger.component)))
            }
            applied = true
            closeChild()
        } catch (failure: Exception) { error = failure.message ?: "请选择有效应用" }
    }
    val needle = SearchIndex.fold(query)
    val rawVisible = rememberApplicationSearch(vm, catalog, needle, directoryActive, profile.selected)
    var showSystemApps by rememberSaveable(draft.key) { mutableStateOf(false) }
    var showSelectedOnly by rememberSaveable(draft.key) { mutableStateOf(false) }
    var manualDialogOpen by rememberSaveable(draft.key) { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val visible = remember(rawVisible, showSystemApps, showSelectedOnly, selection.packages, profile.selected) {
        filterAndSortApplications(
            rawVisible,
            showSystemApps,
            hasSelection = selection.packages.isNotEmpty(),
            showSelectedOnly = showSelectedOnly,
        ) { entry ->
            profile.selectedKey(entry.application.packageName, selection.packages) in selection.packages
        }
    }
    val installed = catalog.rows.byPackage.keys
    val missing = remember(selection.packages, installed, catalog.ready, profile.selected, profile.scope) { selection.packages.filter { profile.missing(it, installed, catalog.ready) } }
    val choices = remember(settings) { ApplicationSetCapabilities.builtins.map { it.id to it.name } + settings.sets.map { it.id to it.name } }
    val counts = catalog.rows.builtinCounts
    val browseList = rememberApplicationListState("", profile.selected?.key?.encoded)
    val browseSetsList = rememberApplicationListState("", profile.selected?.key?.encoded)
    val searchList = rememberApplicationListState(needle, profile.selected?.key?.encoded)
    val searchSetsList = rememberApplicationListState(needle, profile.selected?.key?.encoded)
    val topBarScroll = MiuixScrollBehavior()
    LaunchedEffect(mode, pages.selectedIndex) {
        topBarScroll.state.overscrollOffset = 0f
    }
    val contentScrolled by remember(mode, pages, browseList, browseSetsList) {
        derivedStateOf {
            if (mode != "SELECT") false
            else (if (pages.selectedIndex == 1) browseSetsList else browseList).canScrollBackward
        }
    }
    SearchPage("监听应用", query, { if (accepts()) query = it }, searchLabel = "搜索应用或应用集", stationary = true, showSearchBar = mode == "SELECT",
        scrollBehavior = topBarScroll, isContentScrolled = contentScrolled, contentOwnsScrollConnection = true, searchScrollOffset = {
        val list = if (pages.selectedIndex == 0) searchList else searchSetsList
        if (list.firstVisibleItemIndex > 0) Float.MAX_VALUE else list.firstVisibleItemScrollOffset.toFloat()
    }, back = ::leave, actions = {
        if (mode == "SELECT" && pages.selectedIndex == 0) {
            ApplicationFilterMenu(
                showSystemApps = showSystemApps,
                onToggleSystemApps = { showSystemApps = it },
                enabled = accepts(),
                showSelectedOnly = showSelectedOnly,
                onToggleSelectedOnly = { showSelectedOnly = it },
                onSelectAll = {
                    if (!accepts()) return@ApplicationFilterMenu
                    var next = currentTargets().packages
                    visible.forEach { entry -> next = profile.toggle(entry.application.packageName, next, true) }
                    targets(packages = next)
                },
                onDeselectAll = {
                    if (!accepts()) return@ApplicationFilterMenu
                    var next = currentTargets().packages
                    visible.forEach { entry -> next = profile.toggle(entry.application.packageName, next, false) }
                    targets(packages = next)
                },
                onInvertSelection = {
                    if (!accepts()) return@ApplicationFilterMenu
                    var next = currentTargets().packages
                    visible.forEach { entry ->
                        val pkg = entry.application.packageName
                        val wasSelected = profile.selectedKey(pkg, next) in next
                        next = profile.toggle(pkg, next, !wasSelected)
                    }
                    targets(packages = next)
                },
                onManualInput = { if (accepts()) manualDialogOpen = true },
                onImportPackages = { raw ->
                    if (!accepts()) return@ApplicationFilterMenu
                    val imported = raw.lines().map(String::trim).filter(String::isNotBlank)
                    if (imported.isNotEmpty()) {
                        targets(packages = currentTargets().packages + imported)
                        vm.notice.value = "已导入 ${imported.size} 个包名"
                    }
                },
                onExportPackages = { currentTargets().packages.joinToString("\n") },
                onNotice = { vm.notice.value = it },
            )
        }
        TopBarIconButton(
            icon = AppSymbols.Apps,
            contentDescription = "管理应用集",
            enabled = accepts(),
            modifier = Modifier.testTag("application_set_manage"),
            onClick = { if (accepts()) open(Route.ApplicationSetManager(managerKey)) },
        )
        TopBarIconButton(
            icon = AppSymbols.Ok,
            contentDescription = "确定选择",
            enabled = accepts() || applied,
            modifier = Modifier.testTag("application_picker_save"),
            onClick = ::save,
        )
    }, onSearchVisibility = pages::searchVisibility, extra = {
        HukoriReveal(mode == "SELECT", scene = HukoriDisclosureScene.DependentField) {
            HukoriSegmentedTabRow(
                labels = listOf("应用", "应用集"),
                selected = pages.selectedIndex,
                onSelect = { page -> if (accepts()) pages.selectPage(page) },
                height = 46.dp,
                enlargedLabels = true,
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
                tagPrefix = "trigger_app_picker_tabs",
            )
        }
    }) { padding, searching ->
        val layoutDirection = LocalLayoutDirection.current
        val pageContentPadding = remember(padding, layoutDirection) {
            PaddingValues(
                start = padding.calculateStartPadding(layoutDirection) + 12.dp,
                end = padding.calculateEndPadding(layoutDirection) + 12.dp,
                top = padding.calculateTopPadding() + 4.dp,
                bottom = padding.calculateBottomPadding() + 12.dp,
            )
        }
        Column(Modifier.fillMaxSize().consumeWindowInsets(padding).imePadding()) {
            HukoriReveal(mode == "MATCH", scene = HukoriDisclosureScene.DependentField) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)) {
                    FormPreferences(Modifier.padding(horizontal = 12.dp)) {
                        CapabilityChoice("筛选方式", mode, listOf("SELECT", "MATCH"), valueLabel = { if (it == "SELECT") "选择应用" else "包名匹配" }) { if (accepts()) mode = it }
                    }
                    FormFields(Modifier.padding(12.dp)) {
                        TriggerMatchField(TriggerTextMatching.withMatch(selectionSpec, "packageName", match), TriggerTextField("packageName", "应用包名")) { update(it) }
                    }
                }
            }
            fun LazyListScope.pickerRows(page: Int) {
                    item("mode") {
                        FormPreferences(Modifier.formItemGap(12.dp)) {
                            CapabilityChoice("筛选方式", mode, listOf("SELECT", "MATCH"), valueLabel = { if (it == "SELECT") "选择应用" else "包名匹配" }) { if (accepts()) mode = it }
                        }
                    }
                    item("selection") { FormPreferences(Modifier.formItemGap(12.dp)) {
                        BasicComponent(title = "监听范围", summary = ApplicationTargetSelection.summary(selectionSpec), endActions = {
                            EditorIcon("ClearAll", "清空选择，监听任意应用", enabled = accepts(), click = { targets(emptySet(), emptySet()) })
                        })
                    } }
                    item("profile") { PickerProfileChoice(profile, accepts()) }
                    if (page == 0) {
                        if (apps == null) item("loading") { Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) { InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) } }
                        items(missing, key = { "missing:$it" }) { pkg ->
                            ApplicationSelectCardRow(
                                appName = pkg,
                                packageName = pkg,
                                summary = if (profile.unavailable(pkg)) "所属资料暂不可用" else "当前未安装",
                                selected = true,
                                multi = true,
                                missing = true,
                                modifier = Modifier.animateItem(),
                                onToggle = { targets(currentTargets().packages - pkg) },
                            )
                        }
                        if (apps != null) {
                            val visibleSelected = visible.count { profile.selectedKey(it.application.packageName, selection.packages) in selection.packages }
                            val hiddenSystemSelected = if (showSystemApps || showSelectedOnly || selection.packages.isEmpty()) 0
                            else catalog.entries.count {
                                it.application.isSystem &&
                                    profile.selectedKey(it.application.packageName, selection.packages) in selection.packages &&
                                    (needle.isEmpty() || it.searchKey.contains(needle))
                            }
                            item("count") {
                                ApplicationListCountHeader(
                                    selectedCount = visibleSelected,
                                    totalCount = visible.size,
                                    hiddenSystemSelectedCount = hiddenSystemSelected,
                                )
                            }
                        }
                        items(visible, key = { it.application.packageName }) { entry ->
                            val app = entry.application
                            val target = profile.selectedKey(app.packageName, selection.packages)
                            ApplicationSelectCardRow(
                                appName = app.label,
                                packageName = app.packageName,
                                selected = target in selection.packages,
                                multi = true,
                                modifier = Modifier.animateItem(),
                                onToggle = { checked -> targets(profile.toggle(app.packageName, currentTargets().packages, checked)) },
                            )
                        }
                        item("empty") {
                            HukoriReveal(apps != null && visible.isEmpty(), scene = HukoriDisclosureScene.DependentField) {
                                HintText(if (showSelectedOnly) "当前没有已选中的应用" else "没有匹配的应用")
                            }
                        }
                    } else {
                        items(choices.filter { (id, name) -> needle in SearchIndex.fold("$id $name ${settings.find(id)?.description.orEmpty()}") }, key = { it.first }) { (id, name) ->
                            val choice = if (ApplicationSetCapabilities.isBuiltin(id)) profile.selectedKey(id, selection.setIds) else id
                            val count = if (ApplicationSetCapabilities.isBuiltin(id)) counts[id]?.takeIf { catalog.ready && (id != ApplicationSetCapabilities.XPOSED || catalog.modulesReady) } else settings.find(id)?.packages?.size
                            val customSet = remember(id, settings) { settings.find(id) }
                            Card(Modifier.animateItem().fillMaxWidth().padding(bottom = 12.dp)) {
                                CheckboxPreference(
                                    title = name,
                                    summary = count?.let { "$it 个应用" } ?: "预设应用集",
                                    checked = choice in selection.setIds,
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
                                        targets(ids = if (ApplicationSetCapabilities.isBuiltin(id)) profile.toggle(id, currentTargets().setIds, checked) else if (checked) currentTargets().setIds + choice else currentTargets().setIds - choice)
                                    },
                                )
                            }
                        }
                        items(selection.setIds.filter { selected -> choices.none { it.first == selected.substringBefore('@') } || '@' in selected && profile.unavailable(selected) }, key = { "missing:$it" }) { id ->
                            Card(Modifier.animateItem().fillMaxWidth().padding(bottom = 12.dp)) {
                                CheckboxPreference(
                                    title = id,
                                    summary = if (profile.unavailable(id)) "所属资料暂不可用" else "应用集不存在",
                                    checked = true,
                                    checkboxLocation = CheckboxLocation.End,
                                    onCheckedChange = { targets(ids = currentTargets().setIds - id) },
                                )
                            }
                        }
                    }
            }
            if(mode == "SELECT") {
                if(searching) {
                    HukoriSegmentedTabRow(
                        labels = listOf("应用", "应用集"),
                        selected = pages.selectedIndex,
                        onSelect = { page -> if (accepts()) pages.selectPage(page) },
                        height = 46.dp,
                        enlargedLabels = true,
                        modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
                        tagPrefix = "trigger_app_picker_search_tabs",
                    )
                }
                HorizontalPager(state=pages.layout(searching), flingBehavior=rememberApplicationPickerFlingBehavior(pages.layout(searching)), overscrollEffect=null,
                    userScrollEnabled=accepts()&&LocalHukoriContentActive.current,modifier=Modifier.weight(1f)) { page ->
                    val onOverscroll: (Float) -> Unit = remember(topBarScroll.state, page, pages) {
                        { offset -> if (pages.selectedIndex == page) topBarScroll.state.overscrollOffset = offset }
                    }
                    ApplicationRefreshContainer(
                        isRefreshing = refreshing,
                        onRefresh = {
                            if (accepts() && !refreshing) {
                                refreshing = true
                                scope.launch {
                                    try {
                                        refreshApplicationCatalog(vm, page == 1)
                                    } finally {
                                        refreshing = false
                                    }
                                }
                            }
                        },
                        topPadding = if (searching) 0.dp else padding.calculateTopPadding(),
                    ) {
                        LazyColumn(Modifier.fillMaxSize()
                            .scrollEndHaptic()
                            .overScrollVertical(onOffsetChanged = onOverscroll)
                            .nestedScroll(topBarScroll.nestedScrollConnection)
                            .testTag(if(apps == null) "application_list_loading" else "application_list_ready"),
                            state=if(searching) { if(page == 0) searchList else searchSetsList } else { if(page == 0) browseList else browseSetsList },
                            overscrollEffect = null,
                            contentPadding=if(searching) PaddingValues(12.dp) else pageContentPadding) { pickerRows(page) }
                    }
                }
            }
            HukoriReveal(error.isNotEmpty() || catalog.failure != null, scene = HukoriDisclosureScene.ValidationMessage) {
                HintText(error.ifBlank { catalog.failure?.message.orEmpty() }, true, Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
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
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                        top.yukonga.miuix.kmp.basic.TextButton(
                            text = "取消",
                            onClick = { manualDialogOpen = false },
                            modifier = Modifier.weight(1f),
                        )
                        top.yukonga.miuix.kmp.basic.TextButton(
                            text = "确定",
                            onClick = {
                                val added = manual.lines().map(String::trim).filter(String::isNotBlank)
                                if (accepts() && added.isNotEmpty()) {
                                    targets(currentTargets().packages + added)
                                    manual = ""
                                }
                                manualDialogOpen = false
                            },
                            enabled = accepts() && manual.isNotBlank(),
                            modifier = Modifier.weight(1f),
                            colors = top.yukonga.miuix.kmp.basic.ButtonDefaults.textButtonColorsPrimary(),
                        )
                    }
                },
            ) {
                FormFields {
                    EditorField("手动填写包名 / 每行一个", manual, true) { if (accepts()) manual = it }
                }
            }
        }
        DiscardNodeDialog(discard && active, { discard = false }, ::closeChild)
        fun recover(restore: Boolean) {
            if (!active || busy) return
            busy = true
            scope.launch {
                try { if (restore) draft.restoreRecovery() else draft.declineRecovery() }
                catch (failure: Exception) { error = failure.message ?: "选择草稿恢复失败" }
                finally { busy = false }
            }
        }
        RecoveryDialog(recovery != null && active, { recover(true) }, { recover(false) })
    }
}
