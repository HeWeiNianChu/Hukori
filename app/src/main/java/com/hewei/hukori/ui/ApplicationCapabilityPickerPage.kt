package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import com.hewei.hukori.store.SearchIndex
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator

/** Single application draft. Only explicit confirmation applies one field to its node draft. */
@Composable internal fun ApplicationCapabilityPickerPage(vm:HukoriViewModel,edit:NodeEditSession,back:()->Unit,template:ScriptNode?=null) {
    fun currentPackage():String {
        val node=requireNotNull(edit.value.node)
        return (SystemControls.values(if(template==null)node else template.copy(boundParameters=requireNotNull(node.component).arguments))["packageName"] as? JsonPrimitive)?.content.orEmpty()
    }
    val provider=template?.provider ?: requireNotNull(edit.value.node).provider
    val multiple=provider in setOf(ApplicationCapabilities.RUNNING,ApplicationCapabilities.FOREGROUND)
    val initial=remember(edit.key) { currentPackage() }
    // Save one draft value and notify the exit guard within the input event.
    val selection = rememberSaveable(edit.key, saver = Saver<MutableStateFlow<String>, String>(
        save = { it.value }, restore = { MutableStateFlow(it) },
    )) { MutableStateFlow(initial) }
    val selected by selection.collectAsState()
    var query by rememberSaveable(edit.key) { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var alive by remember { mutableStateOf(true) }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    DisposableEffect(Unit) { onDispose { alive=false } }
    fun acceptsInput()=alive && active && !edit.closed
    val catalog=rememberApplicationCatalog(vm,active)
    val apps=catalog.entries.takeIf { catalog.ready || it.isNotEmpty() }
    val directoryError=catalog.failure?.let { it.message ?: "应用列表不可用，可填写包名" }.orEmpty()
    fun leave() { if(acceptsInput()) { if(selection.value!=initial)discard=true else back() } }
    LiveEditBackHandler(selection, { selection.value!=initial }, enabled=!discard, onBack=::leave)
    fun save() {
        if(!acceptsInput())return
        try {
            val selected=selection.value
            val value=edit.value;val node=requireNotNull(value.node);val pkg=currentPackage()
            check(pkg==initial) { "应用选择已在其他位置修改" }
            require(selected.isNotBlank()) { "请选择应用或填写包名" }
            // A child picker validates its own field; unfinished parent fields stay editable.
            ApplicationCapabilities.parse(ScriptNode(provider=provider,configuration=mapOf("packageName" to JsonPrimitive(selected))),deferred=true)
            val configuration=node.configuration+("packageName" to JsonPrimitive(selected))
            edit.update(value.copy(node=if(template==null)node.copy(configuration=configuration,boundParameters=node.boundParameters-"packageName")
                else node.copy(component=requireNotNull(node.component).copy(arguments=requireNotNull(node.component).arguments+("packageName" to JsonPrimitive(selected))))))
            back()
        } catch(t:Throwable) { error=t.message ?: "请选择有效应用" }
    }
    val needle = SearchIndex.fold(query)
    val rawShown = rememberApplicationSearch(vm, catalog, needle, active)
    var showSystemApps by rememberSaveable(edit.key) { mutableStateOf(false) }
    var showSelectedOnly by rememberSaveable(edit.key) { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val selectedSet = remember(selected) { selected.lines().map(String::trim).filter(String::isNotBlank).toSet() }
    val shown = remember(rawShown, showSystemApps, showSelectedOnly, selectedSet) {
        filterAndSortApplications(
            rawShown,
            showSystemApps,
            hasSelection = selectedSet.isNotEmpty(),
            showSelectedOnly = showSelectedOnly,
        ) { it.application.packageName in selectedSet }
    }
    SearchPage("选择应用", query, { if (acceptsInput()) query = it }, searchLabel = "搜索应用或包名", stationary = true, back = ::leave, actions = {
        ApplicationFilterMenu(
            showSystemApps = showSystemApps,
            onToggleSystemApps = { showSystemApps = it },
            enabled = acceptsInput(),
            showSelectedOnly = showSelectedOnly,
            onToggleSelectedOnly = { showSelectedOnly = it },
            onSelectAll = if (!multiple) null else {
                {
                    if (acceptsInput()) {
                        val next = (selection.value.lines().filter(String::isNotBlank) + shown.map { it.application.packageName }).distinct()
                        selection.value = next.joinToString("\n")
                    }
                }
            },
            onDeselectAll = if (!multiple) null else {
                {
                    if (acceptsInput()) {
                        val remove = shown.mapTo(mutableSetOf()) { it.application.packageName }
                        selection.value = selection.value.lines().filter { it.isNotBlank() && it !in remove }.joinToString("\n")
                    }
                }
            },
            onInvertSelection = if (!multiple) null else {
                {
                    if (acceptsInput()) {
                        val current = selection.value.lines().filter(String::isNotBlank).toMutableSet()
                        shown.forEach { entry ->
                            val pkg = entry.application.packageName
                            if (!current.add(pkg)) current.remove(pkg)
                        }
                        selection.value = current.joinToString("\n")
                    }
                }
            },
            onImportPackages = if (!multiple) null else { raw ->
                if (acceptsInput()) {
                    val imported = raw.lines().map(String::trim).filter(String::isNotBlank)
                    if (imported.isNotEmpty()) {
                        selection.value = (selection.value.lines().filter(String::isNotBlank) + imported).distinct().joinToString("\n")
                        vm.notice.value = "已导入 ${imported.size} 个包名"
                    }
                }
            },
            onExportPackages = if (!multiple) null else { { selection.value } },
            onNotice = { vm.notice.value = it },
        )
        TopBarIconButton(
            icon = AppSymbols.Ok,
            contentDescription = "确定选择",
            enabled = selected.isNotBlank(),
            modifier = Modifier.testTag("application_capability_save"),
            onClick = ::save,
        )
    }) { padding, _ ->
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
            LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(), contentPadding = PaddingValues(12.dp)) {
                item { FormFields(Modifier.formItemGap(6.dp)) { EditorField(if (multiple) "应用包名（每行一个）" else "应用包名", selected) { if (acceptsInput()) selection.value = it } } }
                item("loading") { HukoriReveal(apps == null, scene = HukoriDisclosureScene.DependentField) {
                    Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = androidx.compose.ui.Alignment.Center) { InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) }
                } }
                if (apps != null) {
                    val visibleSelected = shown.count { it.application.packageName in selectedSet }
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
                        selected = pkg in selectedSet,
                        multi = multiple,
                        modifier = Modifier.animateItem(),
                        onToggle = { checked ->
                            if (acceptsInput()) {
                                selection.value = if (!multiple) {
                                    if (checked) pkg else ""
                                } else {
                                    selection.value.lines().filter(String::isNotBlank).toMutableSet().apply {
                                        if (checked) add(pkg) else remove(pkg)
                                    }.joinToString("\n")
                                }
                            }
                        },
                    )
                }
                item("empty") { HukoriReveal(apps != null && shown.isEmpty(), scene = HukoriDisclosureScene.DependentField) { HintText("没有匹配的应用") } }
                item("error") { HukoriReveal(error.isNotEmpty() || directoryError.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error.ifEmpty { directoryError }, true) } }
            }
        }
        DiscardNodeDialog(discard && active, { if (acceptsInput()) discard = false }, { if (acceptsInput()) back() })
    }
}
