package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.CommandEditSession
import com.hewei.hukori.data.NodeEditSession
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun ApplicationSetChoiceField(vm:HukoriViewModel,selected:String,label:String="应用集",change:(String)->Unit) {
    val settings by vm.repo.applicationSets.collectAsState()
    val editKey=LocalNodeEditKey.current
    val openManager=LocalOpenApplicationSetManager.current
    val managerKey=rememberSaveable(editKey) { "application-set-manager:${java.util.UUID.randomUUID()}" }
    val options=listOf("" to "请选择")+ApplicationSetCapabilities.builtins.map { it.id to it.name }+settings.sets.map { it.id to it.name }+
        listOfNotNull(selected.takeIf { it.isNotBlank() && (ApplicationSetCapabilities.name(settings,it)==null) }?.let { it to "$it / 未找到" })
    FormBlocks {
        FormPreferences {
            CapabilityChoice(label,selected,options.map { it.first },valueLabel={id->options.firstOrNull { it.first==id }?.second ?: id},
                change=change)
        }
        ApplicationSetManagementAction { openManager(managerKey) }
    }
}

@Composable internal fun ApplicationSetFields(vm:HukoriViewModel,editKey:String,provider:String,values:Map<String,JsonElement>,change:(Map<String,JsonElement>)->Unit) {
    val settings by vm.repo.applicationSets.collectAsState()
    val openManager=LocalOpenApplicationSetManager.current
    val managerKey=rememberSaveable(editKey) { "application-set-manager:${java.util.UUID.randomUUID()}" }
    fun text(key:String)=(values[key] as? JsonPrimitive)?.content.orEmpty()
    fun set(key:String,value:String)=change(values+(key to JsonPrimitive(value)))
    val availableSets=listOf("" to "请选择")+ApplicationSetCapabilities.builtins.map { it.id to it.name }+settings.sets.map { it.id to it.name }+
        listOfNotNull(text("setId").takeIf { it.isNotBlank() && ApplicationSetCapabilities.name(settings,it)==null }?.let { it to "$it / 未找到" })
    val canMutate=provider in setOf(ApplicationSetCapabilities.RENAME,ApplicationSetCapabilities.ADD,ApplicationSetCapabilities.REMOVE,ApplicationSetCapabilities.DELETE)
    if(provider==ApplicationSetCapabilities.CREATE) {
        FormFields {
            EditorField("应用集名称",text("name")){set("name",it)}
            EditorField("描述",text("description"),multiline=true){set("description",it)}
            PackageField(vm,editKey,"packageNames",text("packageNames"),multi=true,change=::set)
        }
    } else if(provider in setOf(ApplicationSetCapabilities.RENAME,ApplicationSetCapabilities.ADD,ApplicationSetCapabilities.REMOVE,ApplicationSetCapabilities.DELETE,
            ApplicationSetCapabilities.EXISTS,ApplicationSetCapabilities.CONTAINS)) {
        FormBlocks {
            FormPreferences {
                CapabilityChoice("应用集",text("setId"),availableSets.map{it.first},valueLabel={id->availableSets.firstOrNull{it.first==id}?.second ?: id},
                    disabledReason={id->if(canMutate && ApplicationSetCapabilities.isBuiltin(id))"内置应用集为只读" else null}){set("setId",it)}
            }
            ApplicationSetManagementAction { openManager(managerKey) }
        }
        if(provider==ApplicationSetCapabilities.RENAME) {
            EditorField("应用集名称",text("name")){set("name",it)}
        } else if(provider==ApplicationSetCapabilities.ADD || provider==ApplicationSetCapabilities.REMOVE) {
            PackageField(vm,editKey,"packageNames",text("packageNames"),multi=true,change=::set)
        } else if(provider==ApplicationSetCapabilities.CONTAINS) {
            PackageField(vm,editKey,"packageName",text("packageName"),multi=false,change=::set)
        }
    } else if(provider==ApplicationSetCapabilities.INSTALLED) {
        PackageField(vm,editKey,"packageName",text("packageName"),multi=false,change=::set)
    }
}

/** The independent icon toolbar is a section, not a transparent preference row. */
@Composable private fun ApplicationSetManagementAction(open:()->Unit) {
    Row(Modifier.fillMaxWidth().formContent(FormContentKind.SECTION).testTag("application_set_management_toolbar"),horizontalArrangement=Arrangement.End) {
        EditorIcon("Apps","管理应用集",tag="manage_application_sets",click=open)
    }
}

@Composable private fun PackageField(vm:HukoriViewModel,editKey:String,key:String,value:String,multi:Boolean,
    change:(String,String)->Unit) {
    val open=LocalOpenApplicationFieldPicker.current
    val title=if(multi)"应用包名 / 每行一个" else "应用包名"
    EditorField(title,value,multiline=multi,reference=true,referenceKey=key){change(key,it)}
    FormPreferences {
        PreferenceSurface { ArrowPreference(title="从已安装应用选择",summary=if(value.isBlank())"未选择" else "已配置 ${value.lines().count(String::isNotBlank)} 个应用",
            onClick={open(editKey,key,multi)}) }
    }
}

@Composable internal fun ApplicationFieldPickerPage(vm:HukoriViewModel,editKey:String,fieldKey:String,multi:Boolean,back:()->Unit) {
    val draftKey=rememberSaveable(editKey,fieldKey) { "picker-v2:application-field-picker:${java.util.UUID.randomUUID()}" }
    var loaded by remember(draftKey) { mutableStateOf<Pair<NodeEditSession,CommandEditSession>?>(null) }
    var failure by remember(draftKey) { mutableStateOf("") }
    LaunchedEffect(draftKey) {
        val owner=currentCoroutineContext()
        withContext(NonCancellable) {
            try {
                val edit=withContext(Dispatchers.IO) { vm.repo.edits.obtainNode(editKey) }
                    ?: error("这次节点编辑已结束")
                val node=requireNotNull(edit.value.node)
                val raw=node.configuration+node.boundParameters+node.component?.arguments.orEmpty()
                val initial=RuleDefinition(id=draftKey,automatic=false,hook=null,actions=listOf(
                    ScriptNode(id="selection",configuration=mapOf(fieldKey to JsonPrimitive((raw[fieldKey] as? JsonPrimitive)?.content.orEmpty())))))
                val draft=withContext(Dispatchers.IO) { vm.repo.edits.open(draftKey,initial,false) }
                if(owner.isActive && !edit.closed) loaded=edit to draft
                else { draft.discard();vm.repo.edits.retireClosed(draftKey) }
            } catch(t:Exception) { if(owner.isActive)failure=t.message ?: "无法打开应用选择草稿" }
        }
    }
    val pair=loaded
    if(pair==null) {
        HukoriPage("选择应用",back,fixedTitle=true) { padding ->
            Box(Modifier.fillMaxSize().padding(padding),contentAlignment=androidx.compose.ui.Alignment.Center) {
                if(failure.isBlank())InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) else HintText(failure,true)
            }
        }
    } else NodeInputScope(vm,pair.first) {
        ApplicationFieldPickerContent(vm,pair.first,pair.second,fieldKey,multi,back)
    }
}

@Composable private fun ApplicationFieldPickerContent(vm:HukoriViewModel,edit:NodeEditSession,draft:CommandEditSession,
    fieldKey:String,multi:Boolean,back:()->Unit) {
    fun field(rule:RuleDefinition)=(rule.actions.single().configuration[fieldKey] as? JsonPrimitive)?.content.orEmpty()
    val initial=remember(draft.key) { field(draft.recovery.value?.baseline ?: draft.baseline) }
    val working by draft.working.collectAsState()
    val recovery by draft.recovery.collectAsState()
    val selectedValue=field(working)
    val selected=selectedValue.lines().map(String::trim).filter(String::isNotBlank).distinct()
    var query by rememberSaveable(draft.key){mutableStateOf("")}
    var error by remember { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    var alive by remember { mutableStateOf(true) }
    var closing by remember { mutableStateOf(false) }
    var applied by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    DisposableEffect(Unit) { onDispose { alive=false } }
    fun accepts()=alive && active && !closing && !applied && !draft.closed && !edit.closed && recovery==null
    fun currentValue()=field(draft.working.value)
    fun update(raw:String) {
        if(!accepts())return
        val current=draft.working.value
        draft.update(current.copy(actions=listOf(current.actions.single().copy(configuration=mapOf(fieldKey to JsonPrimitive(raw))))))
    }
    val profile = rememberPickerProfile(vm)
    fun choose(pkg:String,checked:Boolean) {
        val latest=currentValue().lines().map(String::trim).filter(String::isNotBlank)
        update(if(!multi)pkg else profile.toggle(pkg,latest,checked).joinToString("\n"))
    }
    fun closeChild() {
        if(closing || !alive || !active)return
        closing=true
        scope.launch {
            try { withContext(NonCancellable) { draft.discard();vm.repo.edits.retireClosed(draft.key) };if(alive && active)back() }
            catch(t:Exception) { if(alive){error=t.message ?: "无法关闭选择草稿";closing=false} }
        }
    }
    fun leave() { if(alive && active && !closing) { if(currentValue()!=initial && !applied)discard=true else closeChild() } }
    LiveEditBackHandler(draft.working,{true},enabled=!discard,busy=closing,onBack=::leave)
    val directoryActive = active && !closing && !applied && !draft.closed && !edit.closed && recovery == null
    val catalog=rememberProfileCatalog(vm,profile,directoryActive)
    val apps=catalog.entries.takeIf { catalog.ready || it.isNotEmpty() }
    val directoryError=catalog.failure?.let { it.message ?: "应用目录读取失败" }.orEmpty()
    val needle = com.hewei.hukori.store.SearchIndex.fold(query)
    val rawVisible = rememberApplicationSearch(vm, catalog, needle, directoryActive, profile.selected)
    var showSystemApps by rememberSaveable(draft.key) { mutableStateOf(false) }
    var showSelectedOnly by rememberSaveable(draft.key) { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    val visible = remember(rawVisible, showSystemApps, showSelectedOnly, selected, profile.selected) {
        filterAndSortApplications(
            rawVisible,
            showSystemApps,
            hasSelection = selected.isNotEmpty(),
            showSelectedOnly = showSelectedOnly,
        ) { entry ->
            profile.selectedKey(entry.application.packageName, selected) in selected
        }
    }
    val installedPackages = catalog.rows.byPackage.keys
    val missing = remember(selected, installedPackages, catalog.ready, profile.selected, profile.scope) { selected.filter { profile.missing(it, installedPackages, catalog.ready) } }
    fun save() {
        if(applied){closeChild();return}
        if(!accepts())return
        try {
            val currentNode=requireNotNull(edit.value.node)
            val live=currentNode.configuration+currentNode.boundParameters+currentNode.component?.arguments.orEmpty()
            check((live[fieldKey] as? JsonPrimitive)?.content.orEmpty()==initial){"应用字段已在其他位置修改"}
            val raw=currentValue()
            val result=if(multi)ApplicationSetCapabilities.packages(raw,allowEmpty=true).joinToString("\n")
                else raw.trim().also { require(ApplicationReference.validApplication(it)){"请选择有效应用"} }
            val value=edit.value
            val component=currentNode.component
            val nextNode=if(component!=null)currentNode.copy(component=component.copy(arguments=component.arguments+(fieldKey to JsonPrimitive(result))),boundParameters=currentNode.boundParameters-fieldKey)
                else currentNode.copy(configuration=currentNode.configuration+(fieldKey to JsonPrimitive(result)),boundParameters=currentNode.boundParameters-fieldKey)
            edit.update(value.copy(node=nextNode));applied=true;closeChild()
        }catch(t:Throwable){error=t.message ?: "无法保存应用选择"}
    }
    fun recover(restore:Boolean) {
        if(!alive || !active || closing)return
        closing=true
        scope.launch {
            try { if(restore)draft.restoreRecovery()else draft.declineRecovery() }
            catch(t:Exception){if(alive)error=t.message ?: "无法恢复选择草稿"}
            finally {if(alive)closing=false}
        }
    }
    val browseList=rememberApplicationListState("", profile.selected?.key?.encoded)
    val searchList=rememberApplicationListState(needle, profile.selected?.key?.encoded)
    SearchPage("选择应用", query, { if (accepts()) query = it }, searchLabel = "搜索应用或包名", stationary = true, searchScrollOffset = {
        if (searchList.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchList.firstVisibleItemScrollOffset.toFloat()
    }, back = ::leave, actions = {
        ApplicationFilterMenu(
            showSystemApps = showSystemApps,
            onToggleSystemApps = { showSystemApps = it },
            enabled = accepts(),
            showSelectedOnly = showSelectedOnly,
            onToggleSelectedOnly = { showSelectedOnly = it },
            onSelectAll = if (!multi) null else {
                {
                    if (accepts()) {
                        var next = currentValue().lines().map(String::trim).filter(String::isNotBlank).toSet()
                        visible.forEach { entry -> next = profile.toggle(entry.application.packageName, next, true) }
                        update(next.joinToString("\n"))
                    }
                }
            },
            onDeselectAll = if (!multi) null else {
                {
                    if (accepts()) {
                        var next = currentValue().lines().map(String::trim).filter(String::isNotBlank).toSet()
                        visible.forEach { entry -> next = profile.toggle(entry.application.packageName, next, false) }
                        update(next.joinToString("\n"))
                    }
                }
            },
            onInvertSelection = if (!multi) null else {
                {
                    if (accepts()) {
                        var next = currentValue().lines().map(String::trim).filter(String::isNotBlank).toSet()
                        visible.forEach { entry ->
                            val pkg = entry.application.packageName
                            val wasSelected = profile.selectedKey(pkg, next) in next
                            next = profile.toggle(pkg, next, !wasSelected)
                        }
                        update(next.joinToString("\n"))
                    }
                }
            },
            onImportPackages = if (!multi) null else { raw ->
                if (accepts()) {
                    val imported = raw.lines().map(String::trim).filter(String::isNotBlank)
                    if (imported.isNotEmpty()) {
                        val current = currentValue().lines().map(String::trim).filter(String::isNotBlank)
                        update((current + imported).distinct().joinToString("\n"))
                        vm.notice.value = "已导入 ${imported.size} 个包名"
                    }
                }
            },
            onExportPackages = if (!multi) null else { { currentValue() } },
            onNotice = { vm.notice.value = it },
        )
        TopBarIconButton(
            icon = AppSymbols.Ok,
            contentDescription = "确定选择",
            enabled = accepts() || applied,
            modifier = Modifier.testTag("application_field_save"),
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
            androidx.compose.foundation.lazy.LazyColumn(
                Modifier.fillMaxSize().padding(if (searching) PaddingValues(0.dp) else padding)
                    .consumeWindowInsets(padding).imePadding(),
                state = if (searching) searchList else browseList,
                contentPadding = if (searching) searchResultPadding(padding) else PaddingValues(12.dp),
            ) {
                item("profile") { PickerProfileChoice(profile, accepts()) }
                item { FormFields(Modifier.formItemGap(6.dp)) { EditorField(if (multi) "包名 / 每行一个" else "包名", selectedValue, multiline = multi, change = ::update) } }
                item("loading") { HukoriReveal(apps == null, scene = HukoriDisclosureScene.DependentField) { LoadingPlaceholder() } }
                items(missing, key = { "selected-missing:$it" }) { pkg ->
                    ApplicationSelectCardRow(
                        appName = pkg,
                        packageName = pkg,
                        summary = if (profile.unavailable(pkg)) "所属资料暂不可用" else "当前未安装",
                        selected = true,
                        multi = multi,
                        missing = true,
                        modifier = Modifier.animateItem(),
                        onToggle = {
                            if (multi) {
                                update(currentValue().lines().map(String::trim).filter { it.isNotBlank() && it != pkg }.joinToString("\n"))
                            } else {
                                choose(pkg, true)
                            }
                        },
                    )
                }
                if (apps != null) {
                    val visibleSelected = visible.count { profile.selectedKey(it.application.packageName, selected) in selected }
                    item("count") {
                        ApplicationListCountHeader(selectedCount = visibleSelected, totalCount = visible.size)
                    }
                }
                items(visible, key = { it.application.packageName }) { entry ->
                    val app = entry.application
                    val target = profile.selectedKey(app.packageName, selected)
                    val checked = target in selected
                    ApplicationSelectCardRow(
                        appName = app.label,
                        packageName = app.packageName,
                        selected = checked,
                        multi = multi,
                        modifier = Modifier.animateItem(),
                        onToggle = { choose(target, it) },
                    )
                }
                if ((error.isNotBlank() || directoryError.isNotBlank())) item("error") { HintText(error.ifBlank { directoryError }, true) }
            }
        }
        DiscardNodeDialog(discard && active, { if (alive && active) discard = false }, ::closeChild)
        RecoveryDialog(recovery != null && active, { recover(true) }, { recover(false) })
    }
}

/** Only the active page observes the shared process cache. No per-page PackageManager scan. */
@Composable
internal fun rememberApplicationCatalog(vm: HukoriViewModel, active: Boolean, modules: Boolean = false): com.hewei.hukori.runtime.InstalledApplicationCatalog.Snapshot {
    LaunchedEffect(vm, active, modules) { if (active) vm.repo.prepareApplicationCatalog(modules) }
    return rememberApplicationCatalog(vm.repo.applicationCatalog, active)
}

/** A leaving page keeps its last rendered snapshot while releasing its own collector. */
@Composable
internal fun rememberApplicationCatalog(
    snapshots: kotlinx.coroutines.flow.StateFlow<com.hewei.hukori.runtime.InstalledApplicationCatalog.Snapshot>,
    active: Boolean,
): com.hewei.hukori.runtime.InstalledApplicationCatalog.Snapshot {
    val retained = remember(snapshots) { mutableStateOf(com.hewei.hukori.runtime.InstalledApplicationCatalog.Snapshot()) }
    if (!active) return retained.value
    val current by snapshots.collectAsState()
    SideEffect { retained.value = current }
    return current
}

/** Preserve the full list anchor across a search and start each distinct query at its first match. */
@Composable internal fun rememberApplicationListState(query: String, profile: String?): androidx.compose.foundation.lazy.LazyListState =
    key(profile) {
        val full = androidx.compose.foundation.lazy.rememberLazyListState()
        if (query.isBlank()) full else key(query) { androidx.compose.foundation.lazy.rememberLazyListState() }
    }

/** During a cold open the first page is usable, but only the server has a complete search index. */
@Composable
internal fun rememberApplicationSearch(
    vm: HukoriViewModel, catalog: com.hewei.hukori.runtime.InstalledApplicationCatalog.Snapshot,
    needle: String, active: Boolean, profile: com.hewei.hukori.ipc.ApplicationDirectoryWire.Profile? = null,
): List<com.hewei.hukori.data.ApplicationCatalogEntry> {
    if (needle.isEmpty() || catalog.ready) return remember(catalog.rows, needle) { catalog.search(needle) }
    if (!active || catalog.entries.isEmpty()) return emptyList()
    val owner by vm.repo.directoryProfiles.collectAsState()
    val selected = profile ?: owner?.owner ?: return emptyList()
    var matches by remember(vm, selected, catalog.rows, needle) { mutableStateOf(emptyList<com.hewei.hukori.data.ApplicationCatalogEntry>()) }
    LaunchedEffect(vm, selected, catalog.rows, needle) {
        try { matches = vm.repo.searchApplicationDirectory(selected, needle, catalog.revision) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: android.os.RemoteException) { /* The directory owner publishes disconnect/recovery. */ }
        catch (_: IllegalStateException) { /* The active profile or publication changed. */ }
        catch (_: SecurityException) { /* The server revoked this profile. */ }
    }
    return matches
}

internal class ApplicationPickerProfile(
    val scope: com.hewei.hukori.ipc.ApplicationDirectoryWire.Scope?,
    val selected: com.hewei.hukori.ipc.ApplicationDirectoryWire.Profile?,
    val choose: (String) -> Unit,
) {
    fun key(name: String) = selected?.key?.qualify(name) ?: name
    fun selectedKey(name: String, selections: Collection<String>): String = when {
        key(name) in selections -> key(name)
        selected == scope?.owner && name in selections -> name
        else -> key(name)
    }
    fun toggle(value: String, members: Collection<String>, checked: Boolean): Set<String> {
        val key = selected?.key ?: return members.toSet()
        return key.toggleMember(value.substringBefore('@'), scope?.owner?.key, members, checked)
    }
    fun unavailable(value: String): Boolean = scope == null || '@' in value &&
        scope.profiles.none { it.key.encoded == value.substringAfter('@') }
    fun missing(value: String, installed: Set<String>, ready: Boolean): Boolean =
        unavailable(value) || ready && visible(value) && value.substringBefore('@') !in installed
    fun visible(value: String): Boolean = if ('@' in value) value.substringAfter('@') == selected?.key?.encoded else selected == scope?.owner
}

@Composable internal fun rememberPickerProfile(vm: HukoriViewModel, enabled: Boolean = true): ApplicationPickerProfile {
    val scope by vm.repo.directoryProfiles.collectAsState()
    var browsingProfile by rememberSaveable { mutableStateOf("") }
    val current = scope
    val profile = if (browsingProfile.isEmpty() || !enabled) current?.owner else current?.profiles?.find { it.key.encoded == browsingProfile }
    return remember(current, profile) {
        ApplicationPickerProfile(current, profile) { browsingProfile = it }
    }
}

@Composable internal fun PickerProfileChoice(profile: ApplicationPickerProfile, active: Boolean) {
    val scope = profile.scope ?: return
    if (scope.profiles.size <= 1 && profile.selected != null) return
    FormPreferences {
        CapabilityChoice("Android 用户", profile.selected?.key?.encoded.orEmpty(), scope.profiles.map { it.key.encoded },
            valueLabel = { key -> scope.profiles.find { it.key.encoded == key }?.let { row ->
                if (row == scope.owner) "当前用户 ${row.userId}" else "用户 ${row.userId}"
            } ?: "所选资料不可用" }) { if (active) profile.choose(it) }
    }
}

@Composable internal fun rememberProfileCatalog(vm: HukoriViewModel, profile: ApplicationPickerProfile, active: Boolean, modules: Boolean = false): com.hewei.hukori.runtime.InstalledApplicationCatalog.Snapshot {
    val selected = profile.selected
    if (profile.scope == null || selected == profile.scope.owner) return rememberApplicationCatalog(vm, active, modules)
    val unavailable = remember { com.hewei.hukori.runtime.InstalledApplicationCatalog.Snapshot(failure = IllegalStateException("所选资料暂不可用")) }
    if (selected == null) return unavailable
    val flow = remember(vm, selected, profile.scope, active, modules) {
        if (!active) null else vm.repo.applicationCatalog(selected, modules)
    } ?: return unavailable
    return rememberApplicationCatalog(flow, active)
}
