package com.hewei.hukori.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.hewei.hukori.data.fragment
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import kotlin.math.abs

/** One transparent icon style; labels remain available to touch exploration and long press. */
@Composable internal fun EditorIcon(icon:String,label:String,enabled:Boolean=true,selected:Boolean=false,tag:String="",click:()->Unit) {
    HukoriIconAction(controlIcon("material:$icon"),label,Modifier.testTag(tag),
        enabled=enabled && LocalEntryActive.current,selected=selected,onClick=click)
}

@Composable internal fun CollectionLink(
    title: String,
    count: Int,
    name: String = "",
    tag: String = "",
    preview: String = "",
    open: () -> Unit,
) {
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    fun enter() { if (active) open() }
    Card(
        Modifier.fillMaxWidth().testTag(tag),
        onClick = ::enter,
        pressFeedbackType = PressFeedbackType.Sink,
        showIndication = true,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(name.ifBlank { title }, style = MiuixTheme.textStyles.main, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val countText = if (count == 0) "未添加" else "$count 项"
                val subtitle = buildList {
                    if (name.isNotBlank()) add(title)
                    add(countText)
                    if (preview.isNotBlank()) add(preview)
                }.joinToString(" / ")
                Text(
                    text = subtitle,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = AppSymbols.ChevronForward,
                contentDescription = "管理$title",
                modifier = Modifier.padding(start = 8.dp).size(20.dp),
                tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
            )
        }
    }
}

/** Finish creation even if composition exits, then retire drafts that never entered navigation. */
internal suspend fun openCollectionDraft(vm:HukoriViewModel,parentKey:String,fragment:NodeFragment,address:String,
    active:()->Boolean,prepare:(com.hewei.hukori.data.NodeEditSession)->Unit={},open:(com.hewei.hukori.data.NodeEditSession)->Unit) {
    openEditorDraft(acquire={vm.repo.edits.beginNode(parentKey,fragment,collectionAddress=address)},
        discard={it.discard()}) { child ->
        if(active()) { prepare(child);open(child);true } else false
    }
}

@Composable internal fun NodeCollectionLink(
    vm: HukoriViewModel,
    nodeId: String,
    address: String,
    title: String,
    count: Int,
    preview: String = "",
) {
    val parentKey = LocalNodeEditKey.current
    val open = LocalNodeNavigate.current
    val scope = rememberCoroutineScope()
    val parent = vm.repo.edits.nodeEdit(parentKey)
    val observed = parent?.child?.working?.collectAsState()?.value
    val node = observed?.let { NodeTree.find(it.actions + it.conditions, nodeId) }
    var opening by remember { mutableStateOf(false) }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val boundCommandIds = remember(node, address, count) {
        if (count == 0 || node == null) emptyList()
        else runCatching {
            val effective = collectionBody(node, vm)
            if (EditorCollections.type(effective, address) != EditorCollections.Type.STEP) emptyList()
            else EditorCollections.entries(effective, address).mapNotNull { entry ->
                if (entry.value["node"] is JsonObject) null
                else entry.value["commandId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() && it != "请选择指令" }
            }.distinct()
        }.getOrDefault(emptyList())
    }
    var resolvedCommandNames by remember(boundCommandIds) {
        mutableStateOf(
            boundCommandIds.mapNotNull { id ->
                vm.repo.cachedRule(id)?.name?.takeIf(String::isNotBlank)?.let { id to it }
            }.toMap(),
        )
    }
    LaunchedEffect(boundCommandIds) {
        val missing = boundCommandIds.filter { it !in resolvedCommandNames }
        if (missing.isNotEmpty()) {
            val loaded = withContext(Dispatchers.IO) {
                missing.mapNotNull { id ->
                    runCatching { vm.repo.getRule(id).name.takeIf(String::isNotBlank)?.let { id to it } }.getOrNull()
                }.toMap()
            }
            if (loaded.isNotEmpty()) resolvedCommandNames = resolvedCommandNames + loaded
        }
    }
    val autoPreview = remember(node, address, count, preview, resolvedCommandNames) {
        if (preview.isNotBlank() || count == 0 || node == null) preview
        else runCatching {
            val effective = collectionBody(node, vm)
            val entries = EditorCollections.entries(effective, address)
            EditorCollections.previewSummary(entries) { entry ->
                when (entry.type) {
                    EditorCollections.Type.STEP -> {
                        val stepNode = (entry.value["node"] as? JsonObject)?.let {
                            runCatching { Wire.json.decodeFromJsonElement<ScriptNode>(it) }.getOrNull()
                        }
                        if (stepNode != null) nodeTitle(NodeFragment(CapabilityKind.ACTION, node = stepNode), vm)
                        else {
                            val cmdId = entry.value["commandId"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            resolvedCommandNames[cmdId]
                                ?: vm.repo.cachedRule(cmdId)?.name?.takeIf(String::isNotBlank)
                                ?: "绑定指令"
                        }
                    }
                    EditorCollections.Type.EVENT -> runCatching {
                        nodeTitle(NodeFragment(CapabilityKind.TRIGGER, trigger = Wire.json.decodeFromJsonElement(entry.value)), vm)
                    }.getOrDefault(entry.title)
                    EditorCollections.Type.CONDITION -> (entry.value["node"] as? JsonObject)?.let {
                        runCatching { nodeTitle(NodeFragment(CapabilityKind.CONDITION, node = Wire.json.decodeFromJsonElement(it)), vm) }.getOrNull()
                    } ?: entry.name.ifBlank { "条件组" }
                    EditorCollections.Type.ACTION -> runCatching {
                        nodeTitle(NodeFragment(CapabilityKind.ACTION, node = Wire.json.decodeFromJsonElement(entry.value)), vm)
                    }.getOrDefault(entry.title)
                    else -> entry.title
                }
            }
        }.getOrDefault("")
    }
    CollectionLink(
        title = title,
        count = count,
        name = node?.editor?.collections?.get(address).orEmpty(),
        tag = "collection_link_$address",
        preview = autoPreview,
    ) {
        if (!opening && parent != null && !parent.closed) {
            opening = true
            scope.launch {
                try {
                    val current = requireNotNull(parent.child.working.value.fragment(CapabilityKind.ACTION, nodeId))
                    openCollectionDraft(vm, parentKey, current, address, { active && !parent.closed }) { child ->
                        open(Route.NodeCollection(child.key, address))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (active) vm.notice.value = e.message ?: "无法打开管理页"
                } finally {
                    opening = false
                }
            }
        }
    }
}

internal data class ManagedRow(
    val id: String,
    val title: String,
    val summary: String,
    val enabled: Boolean? = null,
    val inverted: Boolean? = null,
)

/**
 * Unified single-line collection manager (CollectionListPage v2).
 * Tap row to edit; tap trailing `⋯` (or long press row) for copy, toggle, invert, reorder and delete.
 * The caller owns the isolated draft. Reorder, copy and delete never publish on their own.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun CollectionListPage(
    title: String,
    originalTitle: String,
    rows: List<ManagedRow>,
    back: () -> Unit,
    save: () -> Unit,
    add: () -> Unit,
    canAdd: Boolean,
    rename: (String) -> Unit = {},
    edit: (String) -> Unit,
    copy: (String) -> Unit,
    delete: (String) -> Unit,
    reorder: (List<String>) -> Unit,
    toggle: (String) -> Unit = {},
    invert: (String) -> Unit = {},
    extraAdd: (() -> Unit)? = null,
    extraLabel: String = "添加条件组",
    bulkAdd: (() -> Unit)? = null,
    bulkLabel: String = "批量添加",
    breadcrumbs: List<String> = emptyList(),
    canDelete: (String) -> Boolean = { true },
    orderOnly: Boolean = false,
    showRename: Boolean = false,
    emptyHint: String = "",
    testRun: ((String) -> Unit)? = null,
    overlay: @Composable () -> Unit = {},
) {
    val list = rememberLazyListState()
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var dragged by remember { mutableStateOf<String?>(null) }
    var pointerY by remember { mutableFloatStateOf(0f) }
    var naming by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    var initialRenameName by rememberSaveable { mutableStateOf("") }
    var confirmRenameDiscard by remember { mutableStateOf(false) }
    val renameAction = rememberPopupAction(naming && active)
    val currentRenameAction by rememberUpdatedState(renameAction)
    var renameAlive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { renameAlive = false } }
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val edge = with(density) { 64.dp.toPx() }
    val speedLimit = with(density) { 12.dp.toPx() }
    val latestRows by rememberUpdatedState(rows)
    val indices = remember(rows) { rows.mapIndexed { i, r -> r.id to i }.toMap() }
    val latestIndices by rememberUpdatedState(indices)
    val latestReorder by rememberUpdatedState(reorder)
    fun move(id: String, index: Int) {
        if (!active) return
        val from = latestIndices[id] ?: return
        if (index in latestRows.indices && from != index) {
            latestReorder(latestRows.map { it.id }.toMutableList().apply { add(index, removeAt(from)) })
        }
    }
    LaunchedEffect(dragged, active) {
        if (!active) { dragged = null; return@LaunchedEffect }
        // Frame-driven only during this owned gesture; cancellation releases the scroll owner.
        while (dragged != null && active) {
            withFrameNanos { }
            val layout = list.layoutInfo
            val speed = when {
                pointerY < layout.viewportStartOffset + edge -> -speedLimit * ((layout.viewportStartOffset + edge - pointerY) / edge).coerceIn(0f, 1f)
                pointerY > layout.viewportEndOffset - edge -> speedLimit * ((pointerY - layout.viewportEndOffset + edge) / edge).coerceIn(0f, 1f)
                else -> 0f
            }
            if (speed != 0f) list.scrollBy(speed)
            layout.visibleItemsInfo.filter { item -> item.key in latestIndices }.minByOrNull { abs(pointerY - (it.offset + it.size / 2f)) }?.let { target ->
                dragged?.let { id -> move(id, latestIndices[target.key] ?: -1) }
            }
        }
    }
    val hasTopMore = !orderOnly && (showRename || bulkAdd != null || extraAdd != null)
    HukoriPage(
        title = title,
        back = back,
        fixedTitle = true,
        actions = {
            if (!orderOnly) {
                TopBarIconButton(
                    onClick = { if (active && canAdd) add() },
                    icon = AppSymbols.Add,
                    contentDescription = "新增$originalTitle",
                    modifier = Modifier.testTag("collection_add"),
                    enabled = canAdd && active,
                )
            }
            if (hasTopMore) {
                val topEntries = remember(showRename, bulkAdd, bulkLabel, extraAdd, extraLabel, canAdd, title, originalTitle) {
                    listOf(
                        DropdownEntry(
                            buildList {
                                if (bulkAdd != null) {
                                    add(hukoriMenuItem(bulkLabel, AppSymbols.ListView, enabled = canAdd) { bulkAdd() })
                                }
                                if (extraAdd != null) {
                                    add(hukoriMenuItem(extraLabel, AppSymbols.AddCircle, enabled = canAdd) { extraAdd() })
                                }
                                if (showRename) {
                                    add(hukoriMenuItem("重命名分组", AppSymbols.Edit) {
                                        val start = title.takeUnless { it == originalTitle }.orEmpty()
                                        initialRenameName = start
                                        name = start
                                        naming = true
                                    })
                                }
                            },
                        ),
                    )
                }
                HukoriIconDropdownMenu(
                    entries = topEntries,
                    maxHeight = commandMenuMaxHeight(),
                    topBarButton = true,
                    modifier = Modifier.testTag("collection_top_more"),
                ) {
                    Icon(AppSymbols.More, "更多操作", Modifier.size(28.dp), tint = MiuixTheme.colorScheme.onSurface)
                }
            }
            TopBarIconButton(
                onClick = { if (active) save() },
                icon = AppSymbols.Ok,
                contentDescription = "保存管理",
                modifier = Modifier.testTag("collection_save"),
                enabled = active,
            )
        },
    ) { padding ->
        val showDrag = orderOnly || rows.size > 1
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
            state = list,
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 24.dp + pageBottomInset),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (breadcrumbs.size > 1) {
                item("collection_breadcrumbs") {
                    Text(
                        text = breadcrumbs.joinToString(" / "),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 16.dp).testTag("collection_breadcrumbs"),
                    )
                }
            }
            item("collection_summary") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    MetaText(if (orderOnly) "$originalTitle / ${rows.size} 项 / 拖动左侧手柄排序" else "$originalTitle / ${rows.size} 项")
                }
            }
            if (rows.isEmpty()) {
                item("empty") {
                    HintText(emptyHint.ifBlank { "暂无$originalTitle，点击右上角加号新增。" })
                }
            }
            items(rows, key = { it.id }) { row ->
                val index = indices.getValue(row.id)
                var menuOpen by remember(row.id) { mutableStateOf(false) }
                val disabled = row.enabled == false
                val titleColor = if (disabled) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.onSurface
                val decoration = if (disabled) TextDecoration.LineThrough else TextDecoration.None
                Card(
                    Modifier
                        .fillMaxWidth()
                        .animateItem()
                        .testTag("collection_row_${row.id}")
                        .zIndex(if (dragged == row.id) 1f else 0f)
                        .graphicsLayer {
                            translationY = if (dragged == row.id) {
                                list.layoutInfo.visibleItemsInfo.find { it.key == row.id }
                                    ?.let { pointerY - (it.offset + it.size / 2f) } ?: 0f
                            } else 0f
                        },
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .semantics {
                                customActions = listOfNotNull(
                                    if (index > 0) CustomAccessibilityAction("上移") { move(row.id, index - 1); true } else null,
                                    if (index < rows.lastIndex) CustomAccessibilityAction("下移") { move(row.id, index + 1); true } else null,
                                )
                            }
                            .padding(start = if (showDrag) 4.dp else 8.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (showDrag) {
                            Box(
                                Modifier
                                    .size(48.dp)
                                    .testTag("collection_drag_${row.id}")
                                    .pointerInput(row.id, active) {
                                        if (!active) return@pointerInput
                                        detectVerticalDragGestures(
                                            onDragStart = {
                                                val item = list.layoutInfo.visibleItemsInfo.find { it.key == row.id }
                                                pointerY = (item?.offset ?: 0) + (item?.size ?: 0) / 2f
                                                dragged = row.id
                                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                            },
                                            onDragEnd = { dragged = null },
                                            onDragCancel = { dragged = null },
                                        ) { change, dragAmount ->
                                            change.consume()
                                            pointerY += dragAmount
                                        }
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    controlIcon("material:DragHandle"),
                                    "拖动排序${row.title}",
                                    modifier = Modifier.size(20.dp),
                                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                                )
                            }
                        }
                        Column(
                            Modifier
                                .weight(1f)
                                .formPreferenceInteraction()
                                .then(
                                    if (orderOnly) Modifier
                                    else Modifier
                                        .testTag("collection_edit_${row.id}")
                                        .combinedClickable(
                                            enabled = active,
                                            onClick = { if (active) edit(row.id) },
                                            onLongClick = { if (active) menuOpen = true },
                                        ),
                                )
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = row.title,
                                style = MiuixTheme.textStyles.main,
                                color = titleColor,
                                textDecoration = decoration,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val summaryText = row.summary.takeIf { it.isNotBlank() && it != row.title }
                            if (summaryText != null) {
                                Text(
                                    text = summaryText,
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    textDecoration = decoration,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        if (orderOnly) {
                            EditorIcon("ArrowUpward", "上移${row.title}", enabled = index > 0, click = { move(row.id, index - 1) })
                            EditorIcon("ArrowDownward", "下移${row.title}", enabled = index < rows.lastIndex, click = { move(row.id, index + 1) })
                        } else {
                            Box {
                                HukoriIconAction(
                                    icon = AppSymbols.More,
                                    label = "更多操作 ${row.title}",
                                    modifier = Modifier.testTag("collection_more_${row.id}"),
                                    enabled = active,
                                    onClick = { menuOpen = true },
                                )
                                CommandPopup(
                                    show = menuOpen,
                                    dismiss = { menuOpen = false },
                                    entries = listOf(
                                        DropdownEntry(
                                            buildList {
                                                if (testRun != null) {
                                                    add(hukoriMenuItem("试运行", AppSymbols.Play) { testRun(row.id) })
                                                }
                                                add(hukoriMenuItem("生成副本", AppSymbols.AddCircle, enabled = canAdd) { copy(row.id) })
                                                row.enabled?.let { enabled ->
                                                    add(
                                                        hukoriMenuItem(
                                                            text = if (enabled) "停用" else "启用",
                                                            icon = if (enabled) AppSymbols.Pause else AppSymbols.Play,
                                                            selected = !enabled,
                                                        ) { toggle(row.id) },
                                                    )
                                                }
                                                row.inverted?.let { inverted ->
                                                    add(
                                                        hukoriMenuItem(
                                                            text = if (inverted) "取消取反" else "取反",
                                                            icon = controlIcon("material:SwapHoriz"),
                                                            selected = inverted,
                                                        ) { invert(row.id) },
                                                    )
                                                }
                                                if (rows.size > 1) {
                                                    add(hukoriMenuItem("上移", controlIcon("material:ArrowUpward"), enabled = index > 0) { move(row.id, index - 1) })
                                                    add(hukoriMenuItem("下移", controlIcon("material:ArrowDownward"), enabled = index < rows.lastIndex) { move(row.id, index + 1) })
                                                }
                                            },
                                        ),
                                        DropdownEntry(
                                            listOf(
                                                hukoriMenuItem("删除", AppSymbols.Delete, enabled = canDelete(row.id)) { delete(row.id) },
                                            ),
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
        fun requestCloseRename() {
            if (name != initialRenameName) confirmRenameDiscard = true else naming = false
        }
        fun commitRename() {
            if (active && renameAlive && naming && currentRenameAction === renameAction) {
                renameAction.execute { rename(name); naming = false }
            }
        }
        FormOverlayDialog(scrollHeader = true, show = naming && active, title = "分组名称", summary = "仅用于编辑时辨认，留空恢复原名称。", onDismissRequest = ::requestCloseRename, onDismissFinished = { confirmRenameDiscard = false }) {
            FormDialogBody(actions = {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("取消", ::requestCloseRename, Modifier.weight(1f))
                    HukoriDialogButton("确定", ::commitRename, Modifier.weight(1f), primary = true)
                }
            }) {
                EditorField("名称", name) { if (it.length <= 256) name = it }
            }
        }
        FormOverlayDialog(
            show = confirmRenameDiscard && naming && active,
            title = "放弃修改？",
            summary = "新分组名称尚未保存。",
            onDismissRequest = { confirmRenameDiscard = false },
            renderInRootScaffold = false,
        ) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HukoriDialogButton("继续编辑", { confirmRenameDiscard = false }, Modifier.fillMaxWidth(), primary = true)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("放弃修改", { confirmRenameDiscard = false; naming = false }, Modifier.weight(1f), destructive = true)
                    HukoriDialogButton("保存", { confirmRenameDiscard = false; commitRename() }, Modifier.weight(1f))
                }
            }
        }
        overlay()
    }
}

internal fun collectionBody(node:ScriptNode,vm:HukoriViewModel):ScriptNode {
    val definition=node.component?.let(vm.repo::cachedCapability) ?: return node
    val body=definition.script ?: return node
    if(body.provider == KeyChordAction.PROVIDER) return CapabilityRules.editorBody(node,definition)
    return node.copy(provider=body.provider,configuration=body.configuration+node.configuration,boundParameters=body.boundParameters+node.boundParameters)
}

@Composable internal fun NodeCollectionPage(vm:HukoriViewModel,route:Route.NodeCollection,back:()->Unit,open:(Route)->Unit) {
    var loaded by remember(route.editKey){mutableStateOf(vm.repo.edits.nodeEdit(route.editKey))}
    var loadError by remember(route.editKey){mutableStateOf("")}
    LaunchedEffect(route.editKey) {
        if(loaded==null)try {
            loaded=withContext(Dispatchers.IO){vm.repo.edits.obtainNode(route.editKey)}
            if(loaded==null)back()
        }catch(e:CancellationException){throw e}catch(e:Exception){loadError=e.message ?: "无法读取管理草稿"}
    }
    val edit=loaded
    if(edit==null){PageList("管理条目",back){item{if(loadError.isBlank())LoadingPlaceholder()else HintText(loadError,true)}};return}
    if(edit.value.trigger?.let(KeyTriggers::providerOf) in KeyTriggers.ids){KeyCollectionPage(vm,edit,route,back,open);return}
    if(edit.kind==CapabilityKind.TRIGGER){HookExpressionCollectionPage(vm,edit,route,back,open);return}
    val observed by edit.child.working.collectAsState()
    val original=observed.fragment(edit.kind,edit.id)?.node ?: return
    val node=collectionBody(original,vm)
    val rows=runCatching { EditorCollections.entries(node,route.address) }.getOrElse {
        PageList("条目已移除",back){item{HintText(it.message ?: "无法读取集合",true)}};return
    }
    val type=EditorCollections.type(node,route.address)
    var commandNames by remember(type == EditorCollections.Type.STEP) { mutableStateOf<Map<String, String>>(emptyMap()) }
    LaunchedEffect(type, rows.size) {
        if (type == EditorCollections.Type.STEP && rows.any { it.value["node"] !is JsonObject }) {
            commandNames = withContext(Dispatchers.IO) {
                runCatching {
                    val query = com.hewei.hukori.store.proto.StoreProto.Query.newBuilder().setKind(1).setLimit(200).build()
                    vm.repo.queryAllIds(query).associateWith { vm.repo.getRule(it).name }
                }.getOrDefault(emptyMap())
            }
        }
    }
    fun rowFragment(row:EditorCollections.Entry):NodeFragment? {
        if(type==EditorCollections.Type.EVENT)return NodeFragment(CapabilityKind.TRIGGER,trigger=Wire.json.decodeFromJsonElement(row.value))
        val value=if(type==EditorCollections.Type.ACTION)row.value else row.value["node"] as? JsonObject ?: return null
        return NodeFragment(if(type==EditorCollections.Type.CONDITION)CapabilityKind.CONDITION else CapabilityKind.ACTION,node=Wire.json.decodeFromJsonElement<ScriptNode>(value))
    }
    fun rowTitle(row:EditorCollections.Entry): String {
        if (type == EditorCollections.Type.STEP && row.value["node"] !is JsonObject) {
            val cmdId = (row.value["commandId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
            return row.name.ifBlank {
                commandNames[cmdId]?.takeIf(String::isNotBlank)
                    ?: vm.repo.cachedRule(cmdId)?.name?.takeIf(String::isNotBlank)
                    ?: "绑定已有指令"
            }
        }
        return row.name.ifBlank { rowFragment(row)?.let { nodeTitle(it, vm) } ?: row.title }
    }
    fun rowSummary(row:EditorCollections.Entry): String {
        val fragment = rowFragment(row)
        if (fragment != null) {
            val def = fragment.component?.let(vm.repo::cachedCapability)
            val base = fragment.configuredSummary(def).trim().ifBlank { nodeTypeTitle(fragment, vm) }
            val parts = buildList {
                if (row.invert == true) add("取反")
                if (base.isNotBlank() && base != rowTitle(row)) add(base)
                if (row.enabled == false) add("已停用")
            }
            return parts.joinToString(" / ")
        }
        if (type == EditorCollections.Type.STEP) {
            val step = runCatching { Wire.json.decodeFromJsonElement<DialogActionStep>(row.value) }.getOrNull()
            return buildList {
                add("绑定已有指令")
                if (step != null && step.arguments.isNotEmpty()) add("${step.arguments.size} 个参数")
                if (step != null && step.returns.isNotEmpty()) add("${step.returns.size} 个返回映射")
            }.joinToString(" / ")
        }
        return row.summary
    }
    val title=node.editor.collections[route.address].orEmpty().ifBlank{type.title}
    val breadcrumbs = remember(observed, node.id, route.address) {
        NodeTree.collectionBreadcrumbs(observed, node.id, route.address)
    }
    val scope=rememberCoroutineScope()
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var error by remember { mutableStateOf("") }
    var opening by remember { mutableStateOf(false) }
    var quickDialog by remember { mutableStateOf<QuickEntryDialogState?>(null) }
    var bulkOpen by rememberSaveable { mutableStateOf(false) }
    var commandBindingStep by remember { mutableStateOf<Pair<DialogActionStep, Boolean>?>(null) }
    val editorActions = rememberNodeEditorActions(edit, enabled = !opening, onFinished = { back() }, onError = { error = it })
    val busy = opening || editorActions.busy
    val ask by edit.confirmExit.collectAsState()
    val recovery by edit.child.recovery.collectAsState()
    fun update(next:ScriptNode) { if(!opening && editorActions.acceptsInput)edit.update(edit.value.copy(node=if(original.component==null)next else next.copy(provider=original.provider,configuration=original.configuration,boundParameters=original.boundParameters))) }
    fun attempt(block:()->Unit) { if(!opening && editorActions.acceptsInput)runCatching(block).onFailure{error=it.message ?: "修改失败"} }
    fun leave() {
        if (opening) return
        if (route.itemId.isBlank() && edit.modified) {
            // Intermediate collection lists write straight back to their parent node's private draft.
            editorActions.finish(true)
        } else {
            editorActions.leave()
        }
    }
    fun save() { if(!opening)editorActions.finish(true) }
    fun replace(values:List<JsonObject>)=update(EditorCollections.set(node,route.address,values))
    fun change(id:String,value:JsonObject)=update(EditorCollections.update(node,route.address,id,value))
    val quickEditable = usesQuickDialogEditor(type, node, route.address)
    val quickAddable = usesQuickAddDialog(type)
    val isNotificationOwner = NotificationSpecs.providerOf(node) in NotificationSpecs.publishers
    fun openItem(id:String) {
        if (opening || !editorActions.acceptsInput) return
        val row = rows.firstOrNull { it.id == id } ?: return
        if (quickEditable) {
            quickDialog = QuickEntryDialogState(id = row.id, type = type, initial = row.value, isNew = false)
            return
        }
        if (type == EditorCollections.Type.STEP) {
            val step = runCatching { Wire.json.decodeFromJsonElement<DialogActionStep>(row.value) }.getOrNull()
            val stepNode = step?.node
            if (stepNode != null) {
                open(Route.CapabilityInstance(edit.key, stepNode.id, CapabilityKind.ACTION))
            } else if (step != null) {
                commandBindingStep = step to false
            }
            return
        }
        if (type == EditorCollections.Type.EVENT) {
            val trigger = runCatching { Wire.json.decodeFromJsonElement<TriggerInstance>(row.value) }.getOrNull()
            if (trigger != null) {
                open(Route.CapabilityInstance(edit.key, trigger.id, CapabilityKind.TRIGGER))
                return
            }
        }
        if (type == EditorCollections.Type.CONDITION && row.value["node"] is JsonObject) {
            val leaf = runCatching { Wire.json.decodeFromJsonElement<ScriptNode>(row.value.getValue("node")) }.getOrNull()
            if (leaf != null) {
                open(Route.CapabilityInstance(edit.key, leaf.id, CapabilityKind.CONDITION))
                return
            }
        }
        if (type == EditorCollections.Type.ACTION) {
            val childNode = runCatching { Wire.json.decodeFromJsonElement<ScriptNode>(row.value) }.getOrNull()
            if (childNode != null) {
                open(Route.CapabilityInstance(edit.key, childNode.id, CapabilityKind.ACTION))
                return
            }
        }
        opening = true
        scope.launch {
            try {
                openCollectionDraft(vm, edit.key, edit.value, route.address, { active && !edit.closed }) { child ->
                    open(Route.NodeCollection(child.key, route.address, id))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (active) error = e.message ?: "无法编辑条目"
            } finally {
                opening = false
            }
        }
    }
    fun add(group: Boolean = false) {
        if (opening || !editorActions.acceptsInput) return
        if (quickAddable && !group) {
            val value = EditorCollections.newEntry(type, rows, false)
            val id = (value["editorId"] ?: value["id"])!!.jsonPrimitive.content
            quickDialog = QuickEntryDialogState(id = id, type = type, initial = value, isNew = true)
            return
        }
        if (type == EditorCollections.Type.STEP) {
            if (group) {
                commandBindingStep = DialogActionStep(commandId = "", editorId = java.util.UUID.randomUUID().toString()) to true
            } else {
                open(Route.Capabilities(CapabilityKind.ACTION, edit.key, InsertionTarget(CapabilityKind.ACTION, containerId = node.id, collectionAddress = route.address)))
            }
            return
        }
        if (type == EditorCollections.Type.EVENT) {
            open(Route.Capabilities(CapabilityKind.TRIGGER, edit.key, InsertionTarget(CapabilityKind.TRIGGER, containerId = node.id, collectionAddress = route.address)))
            return
        }
        if (type == EditorCollections.Type.CONDITION && !group) {
            open(Route.Capabilities(CapabilityKind.CONDITION, edit.key, InsertionTarget(CapabilityKind.CONDITION, containerId = node.id, collectionAddress = route.address)))
            return
        }
        if (type == EditorCollections.Type.ACTION) {
            open(Route.Capabilities(CapabilityKind.ACTION, edit.key, InsertionTarget(CapabilityKind.ACTION, containerId = node.id, collectionAddress = route.address)))
            return
        }
        opening = true
        scope.launch {
            try {
                val value = EditorCollections.newEntry(type, rows, group)
                val next = EditorCollections.set(node, route.address, rows.map { it.value } + value)
                openCollectionDraft(vm, edit.key, edit.value, route.address, { active && !edit.closed }, prepare = { child ->
                    child.update(child.value.copy(node = if (original.component == null) next else next.copy(provider = original.provider, configuration = original.configuration, boundParameters = original.boundParameters)))
                }) { child ->
                    open(Route.NodeCollection(child.key, route.address, (value["editorId"] ?: value["id"])!!.jsonPrimitive.content))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (active) error = e.message ?: "无法新增条目"
            } finally {
                opening = false
            }
        }
    }
    val undo = LocalHukoriUndo.current
    var ownedUndoId by remember(edit.key, undo) { mutableStateOf<Long?>(null) }
    DisposableEffect(edit.key, undo) {
        onDispose { ownedUndoId?.let { undo?.commitPending(it) } }
    }
    fun deleteRow(id:String) {
        val removedIndex = rows.indexOfFirst { it.id == id }
        if (removedIndex < 0) return
        val targetRow = rows[removedIndex]
        val removedValue = targetRow.value
        val removedTitle = rowTitle(targetRow)
        val removedNames = node.editor.collections.filterKeys { it.startsWith("${route.address}/$id/") }
        attempt {
            replace(rows.filterNot { it.id == id }.map { it.value })
            ownedUndoId = undo?.showUndo(
                "已删除「$removedTitle」",
                onUndo = {
                    ownedUndoId = null
                    if (!edit.closed) {
                        runCatching {
                            edit.child.transform { rule ->
                                rule.updateNode(edit.kind, edit.id) { current ->
                                    val currentOriginal = requireNotNull(current.node)
                                    val currentBody = collectionBody(currentOriginal, vm)
                                    val existing = EditorCollections.entries(currentBody, route.address)
                                    if (existing.any { it.id == id }) current else {
                                        val restoredBody = EditorCollections.insertEntry(currentBody, route.address, removedValue, removedIndex)
                                            .let { it.copy(editor = it.editor.copy(collections = it.editor.collections + removedNames)) }
                                        val nextNode = if (currentOriginal.component == null) restoredBody
                                        else restoredBody.copy(
                                            provider = currentOriginal.provider,
                                            configuration = currentOriginal.configuration,
                                            boundParameters = currentOriginal.boundParameters,
                                        )
                                        current.copy(node = nextNode)
                                    }
                                }
                            }
                        }
                    }
                },
                onCommit = { ownedUndoId = null },
            )
        }
    }
    LiveEditBackHandler(edit.child.working,{edit.modified},busy=busy,onBack=::leave)
    val overlay:@Composable ()->Unit={
        FormOverlayDialog(show=error.isNotEmpty(),title="请检查配置",summary=error,onDismissRequest={error=""}){
            if (edit.modified) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("放弃修改", { error = ""; if (!opening) editorActions.finish(false) }, Modifier.weight(1f), destructive = true)
                    HukoriDialogButton("继续编辑", { error = "" }, Modifier.weight(1f), primary = true)
                }
            } else {
                HukoriDialogButton("继续编辑", { error = "" }, Modifier.fillMaxWidth(), primary = true)
            }
        }
        RecoveryDialog(recovery!=null,{scope.launch{edit.restoreRecovery()}},{scope.launch{edit.child.declineRecovery()}}, recovery = recovery)
        DiscardNodeDialog(ask && LocalEntryActive.current,{edit.confirmExit.value=false}, discard = {if(!opening)editorActions.finish(false)}, save = { edit.confirmExit.value = false; save() })
        CollectionQuickEntryDialog(
            state = quickDialog,
            node = node,
            address = route.address,
            onDismiss = { quickDialog = null },
            onConfirm = { request, updatedValue ->
                val result = runCatching {
                    val nextNode = if (request.isNew) {
                        EditorCollections.set(node, route.address, rows.map { it.value } + updatedValue)
                    } else {
                        EditorCollections.update(node, route.address, request.id, updatedValue)
                    }
                    EditorCollections.validateDraft(nextNode, route.address)
                    update(nextNode)
                }
                result.exceptionOrNull()?.message
            },
        )
        BulkDialogItemsDialog(
            show = bulkOpen && active,
            existingCount = rows.size,
            limit = EditorCollections.limit(node, route.address),
            onDismiss = { bulkOpen = false },
            onAddItems = { added -> attempt { replace(rows.map { it.value } + added) } },
        )
        DialogCommandBindingDialog(
            vm = vm,
            step = commandBindingStep?.first,
            isNew = commandBindingStep?.second ?: true,
            notification = isNotificationOwner,
            onDismiss = { commandBindingStep = null },
            onConfirm = { bound ->
                val encoded = Wire.json.encodeToJsonElement(bound).jsonObject
                attempt {
                    if (commandBindingStep?.second == true) {
                        replace(rows.map { it.value } + encoded)
                    } else {
                        change(bound.editorId, encoded)
                    }
                }
            },
        )
    }
    CompositionLocalProvider(LocalNodeEditKey provides edit.key,LocalNodeNavigate provides open,LocalFormWindow provides false) { NodeInputScope(vm,edit) {
        val domain=ExecutionDomains.providerOf(node) in ExecutionDomains.providers
        val flow=FlowCapabilities.providerOf(node) in FlowCapabilities.providers
        val groupRow=rows.find { it.id==route.itemId && it.type==EditorCollections.Type.CONDITION && it.value["node"] !is JsonObject }
        if(domain && groupRow!=null) {
            ExecutionDomainWorkspace(vm,edit,node,groupRow.id,::leave,::save,busy,open,overlay)
        } else if(flow && original.component==null && groupRow!=null) {
            FlowWorkspace(vm,edit,node,route.address.split('/')[1],groupRow.id,::leave,::save,busy,open,overlay, acceptsInput = { !opening && editorActions.acceptsInput })
        } else if((flow || domain) && route.orderOnly) {
            val spec=if(flow)FlowCapabilities.parse(node) else null
            CollectionListPage("排序${type.title}",type.title,rows.mapIndexed{index,row->
                val label=if(type==EditorCollections.Type.BRANCH)flowBranchLabel(FlowCapabilities.providerOf(node)==FlowCapabilities.IF,index,requireNotNull(spec).branches[index]) else rowTitle(row)
                ManagedRow(row.id,label,if(type==EditorCollections.Type.BRANCH)row.typeHint else rowSummary(row))
            },::leave,::save,{},false,{},{},{},{},reorder={ids->attempt{update(FlowEditorLists.reorder(node,route.address,ids))}},orderOnly=true,overlay=overlay)
        } else if(route.itemId.isBlank()) {
            val canAddMore = rows.size < EditorCollections.limit(node, route.address)
            val allowGroupAdd = type in setOf(EditorCollections.Type.STEP, EditorCollections.Type.CONDITION) &&
                canAddMore && route.address.split('/').count { it == "children" } < 6
            val allowBulkAdd = type == EditorCollections.Type.ITEM && canAddMore
            CollectionListPage(
                title = title,
                originalTitle = type.title,
                rows = rows.map { r ->
                    ManagedRow(r.id, rowTitle(r), rowSummary(r), r.enabled, r.invert)
                },
                back = ::leave,
                save = ::save,
                add = { add() },
                canAdd = canAddMore,
                rename = { update(node.copy(editor = node.editor.copy(collections = node.editor.collections + (route.address to it)))) },
                edit = ::openItem,
                copy = { id -> attempt { update(EditorCollections.copyEntry(node, route.address, id)) } },
                delete = ::deleteRow,
                reorder = { ids -> attempt { replace(ids.map { id -> rows.first { it.id == id }.value }) } },
                toggle = { id -> attempt { change(id, EditorCollections.toggle(rows.first { it.id == id })) } },
                invert = { id -> attempt { change(id, EditorCollections.toggle(rows.first { it.id == id }, true)) } },
                extraAdd = if (allowGroupAdd) ({ add(true) }) else null,
                extraLabel = if (type == EditorCollections.Type.STEP) "绑定已有指令" else "添加条件组",
                bulkAdd = if (allowBulkAdd) ({ bulkOpen = true }) else null,
                bulkLabel = "批量添加选项",
                breadcrumbs = breadcrumbs,
                showRename = true,
                canDelete = { type != EditorCollections.Type.BRANCH || rows.size > 1 },
                emptyHint = when {
                    type == EditorCollections.Type.STEP -> "暂无后续动作。点击右上角加号从能力目录添加动作，或在更多菜单中「绑定已有指令」。"
                    allowBulkAdd -> "暂无选项。点击右上角加号逐条添加，或在更多菜单中「批量添加选项」。"
                    else -> ""
                },
                testRun = if (type == EditorCollections.Type.STEP) { stepId ->
                    val targetRow = rows.firstOrNull { it.id == stepId } ?: return@CollectionListPage
                    val embedded = targetRow.value["node"] as? JsonObject
                    if (embedded != null) {
                        runCatching { Wire.json.decodeFromJsonElement<ScriptNode>(embedded) }.onSuccess { childNode ->
                            val snap = observed.copy(name = observed.name.ifBlank { "未命名测试指令" })
                                .singleNodeSnapshot(CapabilityKind.ACTION, childNode)
                            vm.executions.run(snap, actionsOnly = true)
                            vm.postNotice("已提交试运行：${rowTitle(targetRow)}")
                        }.onFailure { vm.postNotice(it.message ?: "无法试运行该动作") }
                    } else {
                        val cmdId = (targetRow.value["commandId"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                        if (cmdId.isBlank()) vm.postNotice("请先绑定一个目标指令")
                        else {
                            vm.executions.runStored(cmdId, actionsOnly = true)
                            vm.postNotice("已提交试运行：${rowTitle(targetRow)}")
                        }
                    }
                } else null,
                overlay = overlay,
            )
        } else {
            val row=rows.firstOrNull{it.id==route.itemId}
            val needsAlias = row != null && (row.type == EditorCollections.Type.HTTP_REQUEST ||
                (row.type == EditorCollections.Type.CONDITION && row.value["node"] !is JsonObject))
            PageList(row?.let(::rowTitle) ?: "条目已移除",::leave,actions={TopBarIconButton(onClick=::save,icon=AppSymbols.Ok,contentDescription="保存条目",enabled=!busy,modifier=Modifier.testTag("collection_item_save"))},overlay=overlay) {
                item { if(row!=null)FormBlocks {
                    if (needsAlias) {
                        EditorField("备注名称（可选）",row.name){attempt{change(row.id,EditorCollections.named(row,it))}}
                    }
                    CollectionItemFields(vm,edit,node,route.address,row){attempt{change(row.id,it)}}
                } }
            }
        }
    } }
}
