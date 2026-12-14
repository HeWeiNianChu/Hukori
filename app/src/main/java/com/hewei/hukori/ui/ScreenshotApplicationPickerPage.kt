package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.store.SearchIndex
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator

/** Single application draft. Only explicit confirmation applies one field to its node draft. */
@Composable internal fun ScreenshotApplicationPickerPage(vm:HukoriViewModel,edit:NodeEditSession,back:()->Unit,template:ScriptNode?=null) {
    fun currentSpec():ScreenshotSpec {
        val node=requireNotNull(edit.value.node)
        return ScreenshotAction.parse(if(template==null)node else template.copy(boundParameters=requireNotNull(node.component).arguments))
    }
    val initial=remember(edit.key) { currentSpec().application }
    var selected by rememberSaveable(edit.key) { mutableStateOf(initial) }
    var query by rememberSaveable(edit.key) { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var alive by remember { mutableStateOf(true) }
    var leaving by remember(edit.key) { mutableStateOf(false) }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val catalog = rememberApplicationCatalog(vm, active && !leaving, modules = false)
    val apps = catalog.entries.takeIf { catalog.ready || it.isNotEmpty() }
    val directoryError = catalog.failure?.let { it.message ?: "应用目录读取失败" }.orEmpty()
    DisposableEffect(Unit) { onDispose { alive=false } }
    fun acceptsInput()=alive && active && !leaving && !edit.closed
    fun finish() { if(acceptsInput()) { leaving=true;back() } }
    fun leave() { if(acceptsInput()) { if(selected!=initial)discard=true else finish() } }
    TransientBackHandler(acceptsInput() && !discard && selected!=initial,::leave)
    fun save() {
        if(!acceptsInput())return
        try {
            val value=edit.value;val node=requireNotNull(value.node);val spec=currentSpec()
            check(spec.application==initial) { "应用选择已在其他位置修改" }
            require(selected.isNotBlank()) { "请选择应用或填写包名" }
            // A child picker validates its own field; unfinished parent coordinates stay editable.
            ScreenshotAction.validate(ScreenshotSpec(uidMode=ScreenshotUidMode.APPLICATION,application=selected),deferred=true)
            val configuration=ScreenshotAction.configuration(spec.copy(version=2,application=selected))
            edit.update(value.copy(node=if(template==null)node.copy(configuration=configuration,boundParameters=node.boundParameters-"screenshot")
                else node.copy(component=requireNotNull(node.component).copy(arguments=requireNotNull(node.component).arguments+configuration))))
            finish()
        } catch(t:Throwable) { error=t.message ?: "请选择有效应用" }
    }
    val needle = SearchIndex.fold(query)
    val rawShown = rememberApplicationSearch(vm, catalog, needle, active && !leaving && !edit.closed)
    var showSystemApps by rememberSaveable(edit.key) { mutableStateOf(false) }
    var showSelectedOnly by rememberSaveable(edit.key) { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val shown = remember(rawShown, showSystemApps, showSelectedOnly, selected) {
        filterAndSortApplications(
            rawShown,
            showSystemApps,
            hasSelection = selected.isNotBlank(),
            showSelectedOnly = showSelectedOnly,
        ) { it.application.packageName == selected }
    }
    val browseList = rememberLazyListState()
    val searchList = rememberLazyListState()
    SearchPage("截图内容应用", query, { if (acceptsInput()) query = it }, searchLabel = "搜索应用或包名", stationary = true, searchScrollOffset = { if (searchList.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchList.firstVisibleItemScrollOffset.toFloat() }, back = ::leave, actions = {
        ApplicationFilterMenu(
            showSystemApps = showSystemApps,
            onToggleSystemApps = { showSystemApps = it },
            enabled = acceptsInput(),
            showSelectedOnly = showSelectedOnly,
            onToggleSelectedOnly = { showSelectedOnly = it },
        )
        TopBarIconButton(
            icon = AppSymbols.Ok,
            contentDescription = "确定选择",
            enabled = selected.isNotBlank(),
            modifier = Modifier.testTag("screenshot_application_save"),
            onClick = ::save,
        )
    }) { padding, searching ->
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
            LazyColumn(Modifier.fillMaxSize().padding(if (searching) PaddingValues(0.dp) else padding).consumeWindowInsets(padding).imePadding(), state = if (searching) searchList else browseList, contentPadding = if (searching) searchResultPadding(padding) else PaddingValues(12.dp)) {
                item { FormFields(Modifier.formItemGap(6.dp)) { EditorField("应用包名", selected) { if (acceptsInput()) selected = it } } }
                item("loading") { HukoriReveal(apps == null, scene = HukoriDisclosureScene.DependentField) {
                    Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = androidx.compose.ui.Alignment.Center) { InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) }
                } }
                if (apps != null) {
                    val visibleSelected = shown.count { it.application.packageName == selected }
                    item("count") {
                        ApplicationListCountHeader(selectedCount = visibleSelected, totalCount = shown.size)
                    }
                }
                items(shown, key = { it.application.packageName }) { entry ->
                    val app = entry.application
                    val pkg = app.packageName
                    ApplicationSelectCardRow(
                        appName = app.label,
                        packageName = pkg,
                        selected = selected == pkg,
                        multi = false,
                        modifier = Modifier.animateItem(),
                        onToggle = { if (acceptsInput()) selected = pkg },
                    )
                }
                item("empty") { HukoriReveal(apps != null && shown.isEmpty(), scene = HukoriDisclosureScene.DependentField) { HintText("没有匹配的应用") } }
                item("error") { HukoriReveal(error.isNotEmpty() || directoryError.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error.ifBlank { directoryError }, true) } }
            }
        }
        DiscardNodeDialog(discard && active, { if (acceptsInput()) discard = false }, ::finish)
    }
}
