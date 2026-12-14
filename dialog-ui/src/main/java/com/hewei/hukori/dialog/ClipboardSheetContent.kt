package com.hewei.hukori.dialog

import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import java.text.DateFormat
import java.util.Date

/** Shared history surface. The host owns window removal and pasting into the original target. */
@Composable
fun ClipboardSheetContent(
    state: ClipboardHistoryUiState,
    compact: Boolean,
    modifier: Modifier = Modifier,
    select: (GlobalClipboardEntry, Boolean?) -> Unit = { entry, _ -> state.copy(entry.id) },
    openSettings: (() -> Unit)? = null,
    listState: LazyListState = state.listState,
    listModifier: Modifier = Modifier,
    listTopInset: Dp = 0.dp,
    inlineSearch: Boolean = true,
    expand: () -> Unit = {},
    collapse: () -> Unit = {},
) {
    val alive = remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    val active by rememberUpdatedState(LocalHukoriContentActive.current)
    DisposableEffect(Unit) { onDispose { alive.set(false) } }
    fun interact(action: () -> Unit) { if (alive.get() && active) action() }
    var delayedLoading by remember { mutableStateOf(false) }
    LaunchedEffect(state.loading) {
        delayedLoading = false
        if (state.loading) { kotlinx.coroutines.delay(150); delayedLoading = true }
    }
    val expandLatest by rememberUpdatedState(expand)
    val collapseLatest by rememberUpdatedState(collapse)
    var verticalDrag by remember { mutableFloatStateOf(0f) }
    val toolbarGesture = Modifier.pointerInput(state) {
        detectVerticalDragGestures(
            onDragStart = { verticalDrag = 0f },
            onVerticalDrag = { change, delta -> if (active && state.interactive) { change.consume(); verticalDrag += delta } },
            onDragEnd = {
                interact {
                    if (verticalDrag < -36.dp.toPx()) expandLatest()
                    else if (verticalDrag > 110.dp.toPx()) collapseLatest()
                }
                verticalDrag = 0f
            }, onDragCancel = { verticalDrag = 0f })
    }
    val feedback = remember { SnackbarHostState() }
    LaunchedEffect(state.notice) {
        if (compact) state.notice?.let { feedback.showSnackbar(it.second) }
    }
    Box(modifier) {
        HukoriPanelSwap(if (state.confirmation.isNotEmpty()) "confirm" else if (state.editing) "editor" else "list",
            backwards = !state.editing, modifier = Modifier.fillMaxSize(), contentKey = { it }) { panel ->
            when (panel) {
                "confirm" -> ClipboardConfirmation(state)
                "editor" -> ClipboardEditor(state)
                else -> Column(Modifier.fillMaxSize()) {
                    if (compact) Row(Modifier.fillMaxWidth().height(42.dp).then(toolbarGesture).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("剪贴板", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text(" ${state.reply?.totalCount ?: 0}", Modifier.weight(1f), fontSize = 12.sp,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                        ClipboardHistoryActions(state, openSettings, compact = true)
                    }
                    HukoriReveal(inlineSearch && state.searchVisible, HukoriDisclosureScene.DependentField) {
                        HukoriInputSearchBar(state.query.text, { state.filter(state.query.copy(text = it)) },
                            state.searchVisible, { state.searchVisible = it }, "搜索剪贴板",
                            { state.filter(state.query.copy(text = it)) }, { state.searchVisible = false; state.filter(state.query.copy(text = "")) },
                            modifier = Modifier.padding(horizontal = 12.dp), compact = compact)
                    }
                    if (state.selected.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("已选 ${state.selected.size}", Modifier.weight(1f), fontSize = 13.sp)
                        HukoriIconAction(AppSymbols.Pin, "批量置顶", enabled = !state.busy) { state.pin(state.selected, true) }
                        HukoriIconAction(AppSymbols.Delete, "删除已选内容", enabled = !state.busy) { state.delete(state.selected) }
                        HukoriIconAction(AppSymbols.Close, "取消选择") { state.clearSelection() }
                    }
                    if (state.error.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(state.error, Modifier.weight(1f), color = MiuixTheme.colorScheme.error, fontSize = 13.sp)
                        HukoriIconAction(AppSymbols.Refresh, "重试") { state.refresh() }
                    }
                    LazyColumn(Modifier.weight(1f).fillMaxWidth().then(listModifier), state = listState,
                        overscrollEffect = if (compact || state.searchVisible) rememberOverscrollEffect() else null,
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = listTopInset + 6.dp, bottom = 64.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val visible = state.entries.filterNot { it.id in state.hidden }
                        if (visible.isEmpty() && state.error.isEmpty()) item(key = "empty") {
                            Box(Modifier.fillMaxWidth().heightIn(min = 100.dp), contentAlignment = Alignment.Center) {
                                if (delayedLoading && state.loading) InfiniteProgressIndicator()
                                else if (!state.loading) Text(if (state.query.text.isEmpty()) "暂无剪贴板历史" else "没有匹配的内容",
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary, fontSize = 13.sp)
                            }
                        }
                        items(visible, key = { it.id }, contentType = { it.kind }) { entry ->
                            ClipboardHistoryRow(entry, state, compact, Modifier.animateItem(),
                                click = { interact { if (state.selected.isEmpty()) select(entry, null) else state.select(entry.id) } },
                                paste = { interact { select(entry, true) } },
                                copy = { interact { if (compact) select(entry, false) else state.copy(entry.id) } })
                        }
                        if (state.reply?.nextOffset != null) item(key = "more") {
                            LaunchedEffect(state.reply?.nextOffset, state.reply?.generation) { state.more() }
                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                TextButton("更多", { state.more() }, enabled = !state.loading)
                            }
                        }
                    }
                }
            }
        }
        if (compact) SnackbarHost(feedback, Modifier.align(Alignment.BottomCenter).padding(12.dp))
        HukoriUndoCapsuleHost(state.undo, Modifier.align(Alignment.BottomCenter).padding(12.dp))
    }
}

@Composable
fun RowScope.ClipboardHistoryActions(state: ClipboardHistoryUiState, settings: (() -> Unit)? = null, compact: Boolean = false, showSearch: Boolean = true) {
    if (showSearch) ClipboardIconAction(compact, AppSymbols.Search, "搜索", selected = state.searchVisible) { state.searchVisible = !state.searchVisible }
    if (compact) ClipboardIconAction(true, AppSymbols.Pin, "仅置顶", selected = state.query.scope == GlobalClipboardScope.PINNED) {
        state.filter(state.query.copy(scope = if (state.query.scope == GlobalClipboardScope.PINNED) GlobalClipboardScope.DEFAULT else GlobalClipboardScope.PINNED))
    }
    ClipboardIconAction(compact, AppSymbols.Add, "新增剪贴板内容", enabled = !state.busy) { state.add() }
    val config = state.reply?.settings
    val options = buildList {
        if (config != null) add(hukoriMenuItem("自动去重", AppSymbols.Copy, selected = config.automaticDeduplication) {
            state.configure(config.copy(automaticDeduplication = !config.automaticDeduplication))
        })
        add(hukoriMenuItem("立即去重整理", AppSymbols.Refresh, onClick = state::deduplicate))
        add(hukoriMenuItem("清空历史", AppSymbols.Delete) { state.confirm("clear") })
        if (settings != null) add(hukoriMenuItem("剪贴板设置", AppSymbols.AppSettings, onClick = settings))
    }
    HukoriIconDropdownMenu(listOf(DropdownEntry(options)), enabled = !state.busy, renderInRootScaffold = !compact,
        minHeight = if (compact) 40.dp else 48.dp, minWidth = if (compact) 40.dp else 48.dp) {
        Icon(AppSymbols.More, "更多操作", Modifier.size(19.dp))
    }
}

@Composable
private fun ClipboardHistoryRow(entry: GlobalClipboardEntry, state: ClipboardHistoryUiState, compact: Boolean,
    modifier: Modifier, click: () -> Unit, paste: () -> Unit, copy: () -> Unit) {
    val currentEntry by rememberUpdatedState(entry)
    val currentActive by rememberUpdatedState(LocalHukoriContentActive.current)
    val density = LocalDensity.current
    val threshold = with(density) { 84.dp.toPx() }
    var drag by remember(entry.id) { mutableFloatStateOf(0f) }
    val swipe = if (!compact) Modifier else Modifier.pointerInput(entry.id, threshold) {
        detectHorizontalDragGestures(onDragStart = { drag = 0f }, onHorizontalDrag = { change, delta ->
            if (currentActive) { change.consume(); drag += delta }
        }, onDragCancel = { drag = 0f }, onDragEnd = {
            if (currentActive) {
                if (drag < -threshold) state.delete(listOf(currentEntry.id))
                if (drag > threshold) state.pin(listOf(currentEntry.id), !currentEntry.pinned)
            }
            drag = 0f
        })
    }
    Card(modifier.fillMaxWidth().then(swipe), cornerRadius = 16.dp, insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        onClick = click, onLongPress = { if (currentActive) state.select(entry.id) },
        pressFeedbackType = PressFeedbackType.Sink, showIndication = true) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (entry.images.isNotEmpty()) ClipboardThumbnail(state, entry)
            Column(Modifier.weight(1f)) {
                val title = if (entry.kind == GlobalClipboardEntryKind.IMAGE) "图片 ${entry.imageWidth}×${entry.imageHeight}" else entry.preview.ifEmpty { entry.label.ifEmpty { clipboardKindName(entry.kind) } }
                Text((if (entry.id in state.selected) "✓ " else "") + title, maxLines = if (compact) 2 else 3,
                    overflow = TextOverflow.Ellipsis, fontSize = if (compact) 13.5.sp else 15.sp,
                    lineHeight = if (compact) 18.5.sp else 21.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (!compact && entry.pinned) Icon(AppSymbols.Pin, "已置顶", Modifier.size(13.dp), tint = MiuixTheme.colorScheme.primary)
                    ClipboardSourceIcon(state, entry.sourcePackage)
                    if (entry.foregroundPackage.isNotEmpty() && entry.foregroundPackage != entry.sourcePackage)
                        ClipboardSourceIcon(state, entry.foregroundPackage)
                    Text(clipboardSourceLabel(entry) + " / " + (if (compact) clipboardRelativeTime(entry.updatedAt) else clipboardTime(entry.updatedAt)) +
                    (if (entry.charCount > 80) " / ${entry.charCount}字" else "") +
                    (if (entry.copyCount > 1) " / ×${entry.copyCount}" else ""),
                    modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontSize = if (compact) 11.sp else 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                }
            }
            if (compact && entry.pinned) ClipboardIconAction(true, AppSymbols.Pin, "取消置顶", selected = true, enabled = !state.busy) { state.pin(listOf(entry.id), false) }
            val menu = listOf(
                hukoriMenuItem(if (entry.pinned) "取消置顶" else "置顶", AppSymbols.Pin) { state.pin(listOf(entry.id), !entry.pinned) },
                hukoriMenuItem("仅复制", AppSymbols.Copy, onClick = copy),
                hukoriMenuItem("粘贴输入", AppSymbols.Paste, enabled = compact, onClick = paste),
                hukoriMenuItem("查看 / 编辑", AppSymbols.Edit) { state.edit(entry.id) },
                hukoriMenuItem("删除", AppSymbols.Delete) { state.delete(listOf(entry.id)) },
            )
            HukoriIconDropdownMenu(listOf(DropdownEntry(menu)), enabled = !state.busy, renderInRootScaffold = !compact,
                minHeight = if (compact) 40.dp else 48.dp, minWidth = if (compact) 32.dp else 48.dp) {
                Icon(AppSymbols.More, "条目操作", Modifier.size(18.dp))
            }
        }
    }
}

@Composable private fun ClipboardIconAction(compact: Boolean, icon: ImageVector, label: String,
    enabled: Boolean = true, selected: Boolean = false, onClick: () -> Unit) {
    if (!compact) { HukoriIconAction(icon, label, enabled = enabled, selected = selected, onClick = onClick); return }
    val active by rememberUpdatedState(LocalHukoriContentActive.current && enabled)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    IconButton(onClick = { if (alive && active) onClick() }, enabled = enabled, modifier = Modifier.size(40.dp),
        minHeight = 40.dp, minWidth = 40.dp) {
        Icon(icon, label, Modifier.size(19.dp), tint = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface)
    }
}

@Composable private fun ClipboardSourceIcon(state: ClipboardHistoryUiState, packageName: String) {
    if (packageName.isEmpty()) return
    val context = LocalContext.current
    val pixels = with(LocalDensity.current) { 13.dp.roundToPx().coerceAtLeast(1) }
    val icon by produceState<android.graphics.Bitmap?>(null, state, context, packageName, pixels) {
        value = withContext(Dispatchers.IO) { runCatching { state.sourceIcon(context, packageName, pixels) }.getOrNull() }
    }
    Box(Modifier.padding(end = 3.dp).size(13.dp)) {
        icon?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) }
    }
}

private fun clipboardRelativeTime(at: Long): String {
    val minutes = ((System.currentTimeMillis() - at).coerceAtLeast(0) / 60_000)
    return when { minutes == 0L -> "刚刚"; minutes < 60 -> "${minutes}分钟前"; minutes < 1440 -> "${minutes / 60}小时前"; else -> clipboardTime(at) }
}

@Composable private fun ClipboardThumbnail(state: ClipboardHistoryUiState, entry: GlobalClipboardEntry) {
    val bitmap by produceState<android.graphics.Bitmap?>(null, state, entry.id, entry.updatedAt) {
        value = withContext(Dispatchers.IO) { runCatching { state.thumbnail(entry) }.getOrNull() }
    }
    Box(Modifier.padding(end = 8.dp).size(44.dp).clip(RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
        bitmap?.let { Image(it.asImageBitmap(), "图片缩略图", Modifier.fillMaxSize()) }
    }
}

@Composable private fun ClipboardEditor(state: ClipboardHistoryUiState) {
    val active by rememberUpdatedState(LocalHukoriContentActive.current && state.editing)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun acceptsInput() = alive && active
    HukoriDialogBody(modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp), actions = {
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HukoriDialogButton("取消", { if (acceptsInput()) state.leaveEditor() }, Modifier.weight(1f), enabled = !state.busy)
            HukoriDialogButton("保存", { if (acceptsInput()) state.save() }, Modifier.weight(1f), enabled = !state.busy)
        }
    }) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                HukoriIconAction(AppSymbols.Back, "返回", enabled = !state.busy, onClick = { if (acceptsInput()) state.leaveEditor() })
                Text(if (state.editor == null) "新增剪贴板" else "查看 / 编辑", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            state.editor?.let { entry ->
                Text("${clipboardSourceLabel(entry)}\n创建：${clipboardTime(entry.createdAt)}\n更新：${clipboardTime(entry.updatedAt)}\n${entry.sourcePackage}" +
                    if (entry.foregroundPackage.isEmpty()) "" else "\n于 ${entry.foregroundPackage}", fontSize = 12.sp,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
            }
            if (!state.editable) Text(state.editor?.uri.orEmpty(), fontSize = 13.sp)
            HukoriTextField(state.draftText, { if (acceptsInput()) state.updateText(it) },
                Modifier.fillMaxWidth(), "内容", enabled = state.editable && !state.busy, singleLine = false, maxLines = 12)
            HukoriTextField(state.draftLabel, { if (acceptsInput()) state.updateLabel(it) },
                Modifier.fillMaxWidth(), "备注", enabled = !state.busy)
            Column {
                SwitchPreference(title = "置顶", checked = state.draftPinned,
                    modifier = Modifier.clip(RoundedCornerShape(16.dp)),
                    onCheckedChange = { if (acceptsInput()) state.updatePinned(it) }, enabled = !state.busy)
                SwitchPreference(title = "同时写入系统剪贴板", checked = state.syncSystem,
                    modifier = Modifier.clip(RoundedCornerShape(16.dp)),
                    onCheckedChange = { if (acceptsInput()) state.updateSync(it) }, enabled = !state.busy)
            }
            if (state.error.isNotEmpty()) Text(state.error, color = MiuixTheme.colorScheme.error)
        }
    }
}

@Composable private fun ClipboardConfirmation(state: ClipboardHistoryUiState) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.confirmation == "restore") {
            Text("恢复未完成的编辑？", fontWeight = FontWeight.SemiBold)
            Text("恢复后仍需保存，才会修改剪贴板历史。")
            HukoriDialogButton("恢复编辑", state::restoreEditor, Modifier.fillMaxWidth())
            HukoriDialogButton("放弃草稿", state::discardEditor, Modifier.fillMaxWidth(), destructive = true)
        } else if (state.confirmation == "discard") {
            Text("放弃修改？", fontWeight = FontWeight.SemiBold)
            Text("未保存的内容会被丢弃。")
            HukoriDialogButton("继续编辑", { state.confirm("") }, Modifier.fillMaxWidth())
            HukoriDialogButton("放弃修改", state::discardEditor, Modifier.fillMaxWidth(), destructive = true)
        } else {
            Text("清空剪贴板历史", fontWeight = FontWeight.SemiBold)
            Text("清空后无法撤销。可以保留置顶内容，或删除全部历史。")
            val total = state.reply?.totalCount ?: 0
            val pinned = state.reply?.pinnedCount ?: 0
            HukoriDialogButton("清空非置顶（${total - pinned} 条）", { state.clear(false) }, Modifier.fillMaxWidth(), enabled = !state.busy)
            HukoriDialogButton("全部删除（含置顶，共 $total 条）", { state.clear(true) }, Modifier.fillMaxWidth(), enabled = !state.busy, destructive = true)
            HukoriDialogButton("取消", { state.confirm("") }, Modifier.fillMaxWidth(), enabled = !state.busy)
        }
        if (state.error.isNotEmpty()) Text(state.error, color = MiuixTheme.colorScheme.error)
    }
}

fun clipboardSourceLabel(entry: GlobalClipboardEntry): String {
    if (entry.origin == "MANUAL") return "手动添加"
    if (entry.origin == "ACTION") return "指令添加"
    val source = entry.sourceAppName.ifEmpty { entry.sourcePackage }.ifEmpty { "来源未知" }
    val foreground = entry.foregroundAppName.ifEmpty { entry.foregroundPackage }
    return if (entry.foregroundPackage.isNotEmpty() && entry.foregroundPackage != entry.sourcePackage) "$source / 于 $foreground" else source
}
private fun clipboardTime(value: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(value))
private fun clipboardKindName(kind: GlobalClipboardEntryKind) = when (kind) {
    GlobalClipboardEntryKind.TEXT -> "文字"; GlobalClipboardEntryKind.LINK -> "链接"; GlobalClipboardEntryKind.HTML -> "富文本"
    GlobalClipboardEntryKind.IMAGE -> "图片"; GlobalClipboardEntryKind.URI -> "链接资源"; GlobalClipboardEntryKind.INTENT -> "意图"; GlobalClipboardEntryKind.MIXED -> "多条目"
}
