package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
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
import top.yukonga.miuix.kmp.preference.RadioButtonPreference

/** Single application draft. Only explicit confirmation applies one field to its node draft. */
@Composable internal fun SensorApplicationPickerPage(vm:HukoriViewModel,edit:NodeEditSession,back:()->Unit,template:ScriptNode?=null) =
    SingleApplicationPickerPage(vm,edit,back,template,"传感器管理应用",scoped = true)

@Composable internal fun SingleApplicationPickerPage(vm:HukoriViewModel,edit:NodeEditSession,back:()->Unit,template:ScriptNode?=null,title:String,shortcut:Boolean=false,packageValue:(()->String)?=null,applyPackage:((String)->Unit)?=null, scoped: Boolean = false, allowEmpty: Boolean = false) {
    fun currentPackage():String {
        packageValue?.let { return it() }
        if(shortcut)return edit.shortcutTarget().let { ApplicationProfileKey.parse(it.profile)?.qualify(it.packageName) ?: it.packageName }
        val node=requireNotNull(edit.value.node)
        val values = SystemControls.values(if(template==null)node else template.copy(boundParameters=requireNotNull(node.component).arguments))
        val pkg = (values["packageName"] as? JsonPrimitive)?.content.orEmpty()
        val user = (values["userId"] as? JsonPrimitive)?.content.orEmpty()
        return if ((values["user"] as? JsonPrimitive)?.content == "SPECIFIC") ApplicationProfileKey.parse(user)?.qualify(pkg) ?: pkg else pkg
    }
    val initial=remember(edit.key) { currentPackage() }
    // One saved draft source also notifies the back guard before another composition.
    val selection = rememberSaveable(edit.key, saver = Saver<MutableStateFlow<String>, String>(
        save = { it.value }, restore = { MutableStateFlow(it) },
    )) { MutableStateFlow(initial) }
    val selected by selection.collectAsState()
    var query by rememberSaveable(edit.key) { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var alive by remember { mutableStateOf(true) }
    var leaving by remember(edit.key) { mutableStateOf(false) }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val profile = rememberPickerProfile(vm, scoped)
    val catalog = if (scoped) rememberProfileCatalog(vm, profile, active && !leaving) else rememberApplicationCatalog(vm, active && !leaving, modules = false)
    val apps = catalog.entries.takeIf { catalog.ready || it.isNotEmpty() }
    val directoryError = catalog.failure?.let { it.message ?: "应用目录读取失败" }.orEmpty()
    DisposableEffect(Unit) { onDispose { alive=false } }
    fun acceptsInput()=alive && active && !leaving && !edit.closed
    fun finish() { if(acceptsInput()) { leaving=true;back() } }
    fun leave() { if(acceptsInput()) { if(selection.value!=initial)discard=true else finish() } }
    LiveEditBackHandler(selection, { shortcut || selection.value!=initial }, enabled=acceptsInput() && !discard, onBack=::leave)
    fun save() {
        if(!acceptsInput())return
        try {
            val selected=selection.value
            val value=edit.value;val pkg=currentPackage()
            check(pkg==initial) { "应用选择已在其他位置修改" }
            require(allowEmpty || selected.isNotBlank()) { "请选择应用或填写包名" }
            // A child picker validates its own field; unfinished parent fields stay editable.
            if (allowEmpty) require(selected.isEmpty() || ApplicationActions.validPackage(selected)) { "请选择当前用户的应用或填写有效包名" }
            else if (scoped && '@' in selected) require(ApplicationReference.validApplication(selected)) { "应用目标无效" }
            else SensorCapabilities.validatePackage(selected,deferred=true)
            if(applyPackage != null) {
                applyPackage(selected)
            } else if(shortcut) {
                val ref = requireNotNull(ApplicationReference.application(selected))
                val targetUser = if (ref.profile == null) -1 else profile.scope?.profiles?.singleOrNull { it.key == ref.profile }?.userId
                    ?: -1
                val target = ShortcutTarget(packageName=ref.name, userId=targetUser, profile=ref.profile?.encoded.orEmpty())
                ShortcutCapabilities.validate(target.copy(id="selection"))
                if(selected!=initial) {
                    edit.capabilityCapture.cancel()
                    edit.setShortcutTarget(target)
                }
            } else {
                val node = requireNotNull(value.node)
                val provider = template?.provider ?: node.provider
                val ref = ApplicationReference.application(selected)
                val change = if (provider in SensorCapabilities.providers && ref?.profile != null) mapOf(
                    "packageName" to JsonPrimitive(ref.name), "user" to JsonPrimitive("SPECIFIC"),
                    "userId" to JsonPrimitive(requireNotNull(ref.profile).encoded),
                ) else if (provider in SensorCapabilities.providers) mapOf(
                    "packageName" to JsonPrimitive(selected), "user" to JsonPrimitive("CURRENT"), "userId" to JsonPrimitive(""),
                ) else mapOf("packageName" to JsonPrimitive(selected))
                val changed = if (template == null) node.copy(configuration=node.configuration + change, boundParameters=node.boundParameters - change.keys)
                    else node.copy(component=requireNotNull(node.component).copy(arguments=requireNotNull(node.component).arguments + change), boundParameters=node.boundParameters - change.keys)
                edit.update(value.copy(node=changed))
            }
            finish()
        } catch(t:Throwable) { error=t.message ?: "请选择有效应用" }
    }
    val needle = SearchIndex.fold(query)
    val rawShown = rememberApplicationSearch(vm, catalog, needle, active && !leaving && !edit.closed, profile.selected)
    var showSystemApps by rememberSaveable(edit.key) { mutableStateOf(false) }
    var showSelectedOnly by rememberSaveable(edit.key) { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val shown = remember(rawShown, showSystemApps, showSelectedOnly, selected, scoped, profile.selected) {
        filterAndSortApplications(
            rawShown,
            showSystemApps,
            hasSelection = selected.isNotBlank(),
            showSelectedOnly = showSelectedOnly,
        ) { entry ->
            val pkg = entry.application.packageName
            val target = if (scoped) profile.selectedKey(pkg, listOf(selected)) else pkg
            selected == target
        }
    }
    val browseList = rememberApplicationListState("", profile.selected?.key?.encoded)
    val searchList = rememberApplicationListState(needle, profile.selected?.key?.encoded)
    SearchPage(title, query, { if (acceptsInput()) query = it }, searchLabel = "搜索应用或包名", stationary = true, searchScrollOffset = { if (searchList.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchList.firstVisibleItemScrollOffset.toFloat() }, back = ::leave, actions = {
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
            enabled = allowEmpty || selected.isNotBlank(),
            modifier = Modifier.testTag("sensor_application_save"),
            onClick = ::save,
        )
    }) { padding, searching ->
        ApplicationRefreshContainer(
            isRefreshing = refreshing,
            onRefresh = {
                if (!refreshing) {
                    refreshing = true
                    scope.launch {
                        try {
                            refreshApplicationCatalog(vm, false)
                        } finally {
                            refreshing = false
                        }
                    }
                }
            },
            topPadding = padding.calculateTopPadding(),
        ) {
            LazyColumn(Modifier.fillMaxSize().padding(if (searching) PaddingValues(0.dp) else padding).consumeWindowInsets(padding).imePadding(), state = if (searching) searchList else browseList, contentPadding = if (searching) searchResultPadding(padding) else PaddingValues(12.dp)) {
                item("error") { HukoriReveal(error.isNotEmpty() || directoryError.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error.ifBlank { directoryError }, true) } }
                if (scoped) item("profile") { PickerProfileChoice(profile, acceptsInput()) }
                if (allowEmpty) item("any-application") { FormPreferences(outlined = false) {
                    PreferenceSurface { RadioButtonPreference(title = "任意应用", selected = selected.isEmpty(),
                        onClick = { if (acceptsInput()) selection.value = "" }) }
                } }
                item { FormFields(Modifier.formItemGap(6.dp)) { EditorField("应用包名", selected) { if (acceptsInput()) selection.value = it } } }
                item("loading") { HukoriReveal(apps == null, scene = HukoriDisclosureScene.DependentField) {
                    Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = androidx.compose.ui.Alignment.Center) { InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) }
                } }
                if (apps != null) {
                    val visibleSelected = shown.count { entry ->
                        val pkg = entry.application.packageName
                        val target = if (scoped) profile.selectedKey(pkg, listOf(selected)) else pkg
                        selected == target
                    }
                    val hiddenSystemSelected = if (showSystemApps || showSelectedOnly || selected.isBlank()) 0
                    else catalog.entries.count { entry ->
                        entry.application.isSystem &&
                            (needle.isEmpty() || entry.searchKey.contains(needle)) &&
                            run {
                                val pkg = entry.application.packageName
                                val target = if (scoped) profile.selectedKey(pkg, listOf(selected)) else pkg
                                selected == target
                            }
                    }
                    item("count") {
                        ApplicationListCountHeader(
                            selectedCount = visibleSelected,
                            totalCount = shown.size,
                            hiddenSystemSelectedCount = hiddenSystemSelected,
                        )
                    }
                }
                items(shown, key = { it.application.packageName }) { entry ->
                    val app = entry.application
                    val pkg = app.packageName
                    val target = if (scoped) profile.selectedKey(pkg, listOf(selected)) else pkg
                    ApplicationSelectCardRow(
                        appName = app.label,
                        packageName = pkg,
                        selected = selected == target,
                        multi = false,
                        modifier = Modifier.animateItem(),
                        onToggle = { if (acceptsInput()) selection.value = target },
                    )
                }
                item("empty") { HukoriReveal(apps != null && shown.isEmpty(), scene = HukoriDisclosureScene.DependentField) { HintText("没有匹配的应用") } }
            }
        }
        DiscardNodeDialog(discard && active, { if (acceptsInput()) discard = false }, ::finish)
    }
}
