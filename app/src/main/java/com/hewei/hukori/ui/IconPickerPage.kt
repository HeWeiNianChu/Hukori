package com.hewei.hukori.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hewei.hukori.ipc.ApplicationDirectoryWire
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.icons.*
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.store.SearchIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

@Composable internal fun IconPickerPage(vm: HukoriViewModel,key: String,back: ()->Unit,component: Boolean = false,selection:String?=null,onChoose:((String)->Unit)?=null) {
    val draft = if(!component && onChoose==null)rememberDraft(vm,key) { RuleDefinition() } else null
    val definition=if(component)remember(key){vm.repo.readDraft(key)?.let { Wire.json.decodeFromString<CapabilityDefinition>(it) }} else null
    val selectedIcon=selection ?: draft?.rule?.icon ?: definition?.icon.orEmpty()
    var query by rememberSaveable { mutableStateOf("") }
    var family by rememberSaveable { mutableStateOf("全部") }
    var category by rememberSaveable { mutableStateOf("常用") }
    val library by produceState<List<IconEntry>>(emptyList()) { value=withContext(Dispatchers.IO){IconRegistry.entries} }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    var completed by remember { mutableStateOf(false) }
    var pendingIcon by remember { mutableStateOf<String?>(null) }
    var selectionError by remember { mutableStateOf("") }
    DisposableEffect(Unit) { onDispose { alive = false } }
    // Built-in icons are independent of the shared application catalog.
    val needsApps = family in listOf("全部", "应用") && (query.isNotBlank() || family == "应用" || category in listOf("应用", "全部", "最近使用"))
    val directoryActive = active && needsApps && !completed
    val profile = rememberPickerProfile(vm, needsApps)
    val catalog = rememberProfileCatalog(vm, profile, directoryActive)
    val appLoadError = catalog.failure != null
    val foundApps = rememberApplicationSearch(vm, catalog, SearchIndex.fold(query), directoryActive, profile.selected)
    val apps = remember(foundApps, catalog.ready, profile.selected, profile.scope?.owner, needsApps) {
        if (!needsApps || !catalog.ready && foundApps.isEmpty()) null else foundApps.map { entry ->
            val pkg = entry.application.packageName
            val id = if (profile.selected == profile.scope?.owner) pkg else profile.key(pkg)
            IconEntry("app://$id", entry.application.label, "应用") { AppSymbols.Layers }
        }
    }

    val entries=remember(library,apps){library+apps.orEmpty()}
    val recent = remember { vm.repo.recentIcons().split('|').filter { it.isNotEmpty() } }
    // SearchPage keeps its browse content during the search transition. Filter
    // outside those two compositions so they share one result per query.
    val browse by produceState<List<IconEntry>>(emptyList(),entries,family,category) {
        value=withContext(Dispatchers.Default){IconCategories.filter(entries,family,category,"",recent)}
    }
    val search by produceState<List<IconEntry>>(emptyList(),entries,family,category,query) {
        value=if(query.isBlank())emptyList()else withContext(Dispatchers.Default){IconCategories.filter(entries,family,category,query,recent)}
    }
    LaunchedEffect(profile.selected, query, family, category, active) { pendingIcon = null; selectionError = "" }
    fun applyIconId(value: String, recordRecent: Boolean) {
        if (!alive || !active || completed) return
        if (onChoose != null) onChoose(value)
        else if (component) {
            val current = vm.repo.readDraft(key)?.let { Wire.json.decodeFromString<CapabilityDefinition>(it) } ?: return
            vm.repo.writeDraft(key, Wire.json.encodeToString(CapabilityDefinition.serializer(), current.copy(icon = value)))
        } else draft!!.update(draft.rule.copy(icon = value))
        completed = true
        if (recordRecent && value.isNotBlank()) {
            vm.repo.saveRecentIcons((listOf(value) + recent).distinct().take(30).joinToString("|"))
        }
        back()
    }
    fun choose(entry: IconEntry, value: String = entry.id) {
        applyIconId(value, recordRecent = true)
    }
    val browseGrid = rememberLazyGridState()
    val searchGrid = rememberLazyGridState()
    SearchPage("选择图标", query, { query = it }, searchLabel = "搜索图标名称或中文关键词", stationary = true, searchScrollOffset = { if (searchGrid.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchGrid.firstVisibleItemScrollOffset.toFloat() }, back = back, actions = {
        if (selectedIcon.isNotBlank()) {
            TopBarIconButton(
                icon = AppSymbols.Reset,
                contentDescription = "恢复默认图标",
                enabled = alive && active && !completed,
                modifier = Modifier.testTag("icon_picker_clear"),
                onClick = { applyIconId("", recordRecent = false) },
            )
        }
    }, extra = {
        HukoriReveal(query.isBlank(), scene = HukoriDisclosureScene.DependentField) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp).testTag("icon_filters"),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.weight(1f)) {
                        FormPreferences {
                            CapabilityChoice("分类", category, IconCategories.names) { category = it }
                        }
                    }
                    Box(Modifier.weight(1f)) {
                        FormPreferences {
                            CapabilityChoice("来源", family, listOf("全部", "Miuix", "Glass", "Material", "Tabler", "应用")) { family = it }
                        }
                    }
                }
                if (needsApps) Box(Modifier.padding(horizontal = 12.dp)) { PickerProfileChoice(profile, active && !completed) }
            }
        }
    }) { padding,searching ->
        val filtered=if(query.isNotBlank())search else browse
        val queryActive = searching || query.isNotBlank()
        LazyVerticalGrid(columns = GridCells.Adaptive((84f * LocalDensity.current.fontScale.coerceAtLeast(1f)).dp),state = if (queryActive) searchGrid else browseGrid, modifier = Modifier.fillMaxSize().padding(if (searching) PaddingValues(0.dp) else padding).testTag(if(queryActive)"icon_search_grid" else "icon_grid"),contentPadding = if (searching) searchResultPadding(padding, com.hewei.hukori.ui.design.pageBottomInset) else PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 12.dp + com.hewei.hukori.ui.design.pageBottomInset),
            horizontalArrangement = Arrangement.spacedBy(6.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item("selection-error", span = { GridItemSpan(maxLineSpan) }) {
                HukoriReveal(selectionError.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(selectionError, true) }
            }
            items(filtered,key = { it.id }) { entry ->
                val ref = remember(entry.id) { entry.id.takeIf { it.startsWith("app://") }?.removePrefix("app://")?.let(ApplicationReference::application) }
                val rowProfile = profile.selected
                val matchesProfile = ref != null && rowProfile != null &&
                    (ref.profile == rowProfile.key || ref.profile == null && rowProfile == profile.scope?.owner)
                val preview = if (directoryActive && matchesProfile) rememberDirectoryIcon(vm, requireNotNull(rowProfile),
                    requireNotNull(ref).name, catalog.revision) else null
                LaunchedEffect(pendingIcon, preview, active) {
                    if (pendingIcon != entry.id || !active || !alive || preview == null) return@LaunchedEffect
                    pendingIcon = null
                    preview.fold(onSuccess = { (_, bytes) ->
                        choose(entry, "data:image/webp;base64," + android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP))
                    }, onFailure = { selectionError = it.message ?: "无法读取所选资料的应用图标" })
                }
                val chosen=entry.id==selectedIcon
                val foreground=if(chosen)MiuixTheme.colorScheme.onTertiaryContainer else MiuixTheme.colorScheme.onSurfaceContainer
                Card(onClick = {
                    if (!active || !alive || completed) return@Card
                    if (ref == null || ref.profile == null) choose(entry)
                    else if (matchesProfile) { selectionError = ""; pendingIcon = entry.id }
                    else selectionError = "所选资料暂不可用"
                },pressFeedbackType=PressFeedbackType.Sink,showIndication=true,
                    modifier = Modifier.animateItem().testTag("icon_tile_${entry.id}").semantics{selected=chosen},colors = CardDefaults.defaultColors(
                    color=if(chosen)MiuixTheme.colorScheme.tertiaryContainer else MiuixTheme.colorScheme.surfaceContainer,contentColor=foreground)) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 14.dp,horizontal = 4.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if(entry.id.startsWith("app://")) {
                            if (pendingIcon == entry.id && preview == null) InfiniteProgressIndicator(Modifier.size(26.dp))
                            else preview?.getOrNull()?.first?.let { Image(it.asImageBitmap(),entry.name,Modifier.size(26.dp)) }
                                ?: Icon(AppSymbols.Layers,entry.name,Modifier.size(26.dp),tint=foreground)
                        } else Icon(entry.vector(),entry.name,Modifier.size(26.dp),tint=foreground)
                        Text(entry.name,color=foreground,style=MiuixTheme.textStyles.footnote2,maxLines=2,overflow=TextOverflow.Ellipsis,textAlign=TextAlign.Center)
                    }
                }
            }
            if(filtered.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) { if(library.isEmpty() || needsApps && apps==null)LoadingPlaceholder() else EmptyState("没有匹配的图标",if(appLoadError)"应用列表不可用" else "尝试图标原名，或选择其他分类",AppSymbols.Search) }
        }
    }
}

@Composable private fun rememberDirectoryIcon(vm: HukoriViewModel, profile: ApplicationDirectoryWire.Profile,
    pkg: String, revision: Long): Result<Pair<android.graphics.Bitmap, ByteArray>>? = key(profile, revision, pkg) {
    produceState<Result<Pair<android.graphics.Bitmap, ByteArray>>?>(null) {
        try {
            val bytes = vm.repo.applicationIcon(profile, pkg, revision)
            value = withContext(Dispatchers.Default) {
                val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                require(bounds.outWidth == ApplicationDirectoryWire.ICON_SIZE && bounds.outHeight == bounds.outWidth)
                Result.success(checkNotNull(android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) to bytes)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (error: Exception) { value = Result.failure(error) }
    }.value
}
