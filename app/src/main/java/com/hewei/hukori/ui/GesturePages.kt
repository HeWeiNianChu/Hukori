package com.hewei.hukori.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Read shared navigation/transition activity at dispatch, including after a child has been disposed. */
@Composable private fun gestureInteraction(enabled: Boolean = true): () -> Boolean {
    val active by rememberUpdatedState(enabled && LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    return remember { { active && alive } }
}

@Composable internal fun GestureFields(
    vm: HukoriViewModel, provider: String, values: Map<String, JsonElement>, description: String? = null, change: (Map<String, JsonElement>) -> Unit,
) {
    fun text(key: String, default: String = "") = (values[key] as? JsonPrimitive)?.content ?: default
    val accepts = gestureInteraction()
    val update by rememberUpdatedState(change)
    val current by rememberUpdatedState(values)
    fun put(key: String, value: String) { if (accepts()) update(current + (key to JsonPrimitive(value))) }
    var selecting by rememberSaveable { mutableStateOf(false) }
    FormFields {
        if (provider in setOf(GestureCapabilities.START, GestureCapabilities.TOGGLE)) {
            EditorField("手势名称", text("name", "手势")) { put("name", it) }
            EditorField("显示屏 ID", text("displayId", "0")) { put("displayId", it) }
            FormPreferences { FormSwitchPreference("显示录制轨迹", text("showTrace", "false") == "true", { put("showTrace", it.toString()) }) }
        }
        if (provider in setOf(GestureCapabilities.STOP, GestureCapabilities.TOGGLE)) {
            EditorField("会话 ID", text("sessionId")) { put("sessionId", it) }
            FormPreferences { FormSwitchPreference("结束时保存到手势库", text("save", "true") == "true", { put("save", it.toString()) }) }
        }
        if (provider == GestureCapabilities.PLAY) {
            EditorField("手势 ID / 自动引用", text("gestureId", GestureCapabilities.RESULT_ID_REFERENCE)) { put("gestureId", it) }
            FormPreferences { ArrowPreference(modifier = Modifier.formPreferenceInteraction(), title = "从手势库选择", summary = "选择具名手势，或在上方填写手势 ID 引用",
                onClick = { if (accepts()) selecting = true }) }
            EditorField("显示屏 ID", text("displayId", "0")) { put("displayId", it) }
            EditorField("回放速度（0.1×–10×）", text("speed", "1")) { put("speed", it) }
            FormPreferences {
                CapabilityChoice("屏幕适配", text("fit", "ORIGINAL"), GestureFit.entries.map { it.name }, {
                    when (it) { "ORIGINAL" -> "原样回放"; "SCALE" -> "缩放到当前尺寸"; else -> "旋转并缩放" }
                }) { put("fit", it) }
            }
            HukoriReveal(text("fit", "ORIGINAL") != "ORIGINAL", scene = HukoriDisclosureScene.ValidationMessage) {
                HintText("坐标适配不能保证目标界面布局相同，可能点到其他位置。请只在确定安全的界面使用。", true)
            }
            HintText("默认引用上一步保存结果的手势 ID，也可从库选择。默认原样、单次回放；尺寸或方向不符会明确停止。跨方向片段最多等待5秒显示变化，不强制旋转。真实触屏会取消回放；需要重复时使用循环动作。", continuation = description)
        } else HintText(when (provider) {
            GestureCapabilities.RECORDING -> "匹配当前用户是否正在采集手势。可用条件取反表示未录制；后端不可用不是未录制。"
            GestureCapabilities.STOP -> "会话 ID 留空时结束当前会话。保存完成后才返回手势 ID；空录制不生成条目。会话 ID 可防止迟到的结束请求影响新录制。"
            GestureCapabilities.TOGGLE -> "结束时，会话 ID 留空表示结束当前会话。开始动作完成后录制继续存在，可跨指令结束。使用悬浮控制条保存或取消；控制条操作不会进入录制。最多10分钟 / 10万采样帧 / 32MiB。"
            else -> "开始动作完成后录制继续存在，可跨指令结束。使用悬浮控制条保存或取消；控制条操作不会进入录制。最多10分钟 / 10万采样帧 / 32MiB。"
        }, continuation = description)
    }
    GesturePicker(vm, selecting && accepts(), { selecting = false }) { id -> put("gestureId", id); selecting = false }
}

@Composable private fun GesturePicker(vm: HukoriViewModel, show: Boolean, dismiss: () -> Unit, select: (String) -> Unit) {
    var rows by remember { mutableStateOf<List<GestureMetadata>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val visible by rememberUpdatedState(show)
    LaunchedEffect(show) {
        if (show) {
            loading = true
            try { rows = withContext(Dispatchers.IO) { vm.repo.gestures() }; error = "" }
            catch (t: CancellationException) { throw t }
            catch (t: Exception) { error = t.message ?: "无法读取手势库" }
            finally { loading = false }
        }
    }
    val visibleAll = remember(rows, pendingDeletedGestureIds.toList()) { rows.filterNot { it.id in pendingDeletedGestureIds } }
    val filtered = remember(visibleAll, query) { visibleAll.filter { it.name.contains(query, true) || it.id.contains(query, true) } }
    FormDialog(show = show, title = "选择手势", scrollHeader = true, onDismissRequest = dismiss) {
        val accepts = gestureInteraction(visible)
        FormDialogBody(actions = { TextButton("取消", { if (accepts()) dismiss() }, Modifier.fillMaxWidth()) }) {
            AppSearchBar(query, { if (accepts()) query = it }, true, {}, "搜索手势", {}, { if (accepts()) query = "" })
            Box(Modifier.fillMaxWidth().height(300.dp)) {
                val state = when { loading -> "loading"; error.isNotBlank() -> "error"; filtered.isEmpty() -> "empty"; else -> "list" }
                HukoriFormSwap(state, animateHeight = false) { mode ->
                    val contentAccepts = gestureInteraction(visible)
                    when (mode) {
                        "loading" -> LoadingPlaceholder()
                        "error" -> HintText(error, true)
                        "empty" -> HintText(if (rows.isEmpty()) "手势库为空，请先录制并保存手势。" else "没有匹配的手势")
                        else -> LazyColumn {
                            items(filtered, key = { it.id }) { row ->
                                FormPreferences(Modifier.animateItem()) {
                                    BasicComponent(modifier = Modifier.formPreferenceInteraction(), title = row.name, summary = "${row.durationMs} ms / ${row.events} 个事件",
                                        onClick = { if (contentAccepts()) select(row.id) })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val pendingDeletedGestureIds = mutableStateListOf<String>()

@Composable internal fun GestureLibraryPage(vm: HukoriViewModel, back: () -> Unit, open: (Route) -> Unit) {
    val generation by vm.repo.generation.collectAsState()
    val runtime by vm.repo.runtime.collectAsState()
    var rows by remember { mutableStateOf<List<GestureMetadata>>(emptyList()) }
    var query by rememberSaveable { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    var showLoading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    var creating by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("手势") }
    var showTrace by rememberSaveable { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val accepts = gestureInteraction()
    val active = LocalEntryActive.current && LocalHukoriContentActive.current
    LaunchedEffect(loading) {
        if (loading) {
            delay(150)
            showLoading = true
        } else {
            showLoading = false
        }
    }
    LaunchedEffect(generation, runtime, revision, active) {
        if (active) {
            loading = true
            try {
                val loaded = withContext(Dispatchers.IO) { vm.repo.gestures() }
                if (accepts()) { rows = loaded; error = "" }
            } catch (t: CancellationException) { throw t }
            catch (t: Exception) { if (accepts()) error = t.message ?: "无法读取手势库" }
            finally { loading = false }
        }
    }
    val visibleAll = remember(rows, pendingDeletedGestureIds.toList()) { rows.filterNot { it.id in pendingDeletedGestureIds } }
    val filtered = remember(visibleAll, query) { visibleAll.filter { it.name.contains(query, true) || it.id.contains(query, true) } }
    OverlaySearchList("手势库", query, { if (accepts()) query = it }, searchLabel = "搜索手势", back = back, actions = {
        EditorIcon("Refresh", "刷新手势库", enabled = !loading && !busy) { if (accepts()) revision++ }
        EditorIcon("Add", "新录制", enabled = !busy) { if (accepts()) creating = true }
    }, overlay = {
        FormDialog(show = creating && active, title = "新录制", scrollHeader = true, onDismissRequest = { if (!busy) creating = false }) {
            val dialogAccepts = gestureInteraction(creating && active)
            FormDialogBody(actions = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("取消", { if (dialogAccepts() && !busy) creating = false }, Modifier.weight(1f), enabled = !busy)
                    HukoriDialogButton("确定", {
                        if (dialogAccepts() && !busy) {
                            val requestedName = name.trim()
                            val requestedTrace = showTrace
                            busy = true
                            scope.launch {
                                try {
                                    withContext(Dispatchers.IO) { vm.repo.gestureControl(ScriptNode(provider = GestureCapabilities.START,
                                        configuration = mapOf("name" to JsonPrimitive(requestedName), "showTrace" to JsonPrimitive(requestedTrace)))) }
                                    if (accepts()) creating = false
                                } catch (t: CancellationException) { throw t }
                                catch (t: Exception) { if (accepts()) error = t.message ?: "无法开始录制" }
                                finally { busy = false }
                            }
                        }
                    }, Modifier.weight(1f), enabled = !busy && name.isNotBlank() && name.trim().length <= 128,
                        primary = true)
                }
            }) {
                EditorField("手势名称", name) { if (dialogAccepts() && !busy) name = it }
                FormPreferences {
                    FormSwitchPreference("显示录制轨迹", showTrace, { if (dialogAccepts() && !busy) showTrace = it })
                }
                HintText("确认后显示待命控制条。切换到目标界面，再按开始；停止会保存到此库。")
                HukoriReveal(error.isNotBlank(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error, true) }
            }
        }
    }) { searching ->
        val visibleRows = if (searching) filtered else visibleAll
        val statusMode = when {
            error.isNotBlank() && !creating -> "error"
            showLoading && visibleAll.isEmpty() -> "loading"
            !loading && visibleRows.isEmpty() -> "empty"
            else -> "none"
        }
        if (statusMode != "none") {
            item(key = "gesture_status") {
                HukoriFormSwap(statusMode, animateHeight = false) { mode ->
                    when (mode) {
                        "loading" -> LoadingPlaceholder()
                        "error" -> HintText(error, true)
                        "empty" -> HintText(if (visibleAll.isEmpty()) "尚未保存手势。点击右上角「+」开始新录制，或在指令中添加开始 / 结束录制动作。" else "没有匹配的手势")
                    }
                }
            }
        }
        items(visibleRows, key = { it.id }) { row ->
            FormPreferences(Modifier.animateItem()) {
                ArrowPreference(modifier = Modifier.formPreferenceInteraction(), title = row.name, summary = "${row.durationMs} ms / ${row.events} 个事件 / ${row.segments} 段" + if (row.truncated) " / 已截断" else "",
                    onClick = { if (accepts()) open(Route.GestureDetail(row.id)) })
            }
        }
    }
}

@Composable internal fun GestureDetailPage(vm: HukoriViewModel, id: String, back: () -> Unit) {
    val generation by vm.repo.generation.collectAsState()
    var metadata by remember(id) { mutableStateOf<GestureMetadata?>(null) }
    var paths by remember(id) { mutableStateOf<List<GesturePreviewPath>>(emptyList()) }
    var usage by remember(id) { mutableStateOf<List<String>>(emptyList()) }
    var error by remember(id) { mutableStateOf("") }
    var loading by remember(id) { mutableStateOf(true) }
    var showLoading by remember(id) { mutableStateOf(false) }
    var busy by remember(id) { mutableStateOf(false) }
    LaunchedEffect(loading) {
        if (loading) {
            delay(150)
            showLoading = true
        } else {
            showLoading = false
        }
    }
    var renaming by rememberSaveable(id) { mutableStateOf(false) }
    var deleting by rememberSaveable(id) { mutableStateOf(false) }
    var name by rememberSaveable(id) { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val accepts = gestureInteraction()
    val active = LocalEntryActive.current && LocalHukoriContentActive.current
    val currentId by rememberUpdatedState(id)
    LaunchedEffect(id, generation, active) {
        if (active) {
            loading = true
            try {
                val result = withContext(Dispatchers.IO) { Triple(vm.repo.gestureMetadata(id) ?: error("手势已删除"), vm.repo.previewGesture(id), vm.repo.gestureUsage(id)) }
                if (accepts() && currentId == id) { metadata = result.first; paths = result.second; usage = result.third; error = "" }
            } catch (t: CancellationException) { throw t }
            catch (t: Exception) { if (accepts() && currentId == id) error = t.message ?: "无法读取手势" }
            finally { loading = false }
        }
    }
    val undo = LocalHukoriUndo.current
    fun renameGesture() {
        if (!accepts() || busy || currentId != id) return
        val requestedName = name
        busy = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { vm.repo.renameGesture(id, requestedName) }
                if (accepts() && currentId == id) renaming = false
            } catch (t: CancellationException) { throw t }
            catch (t: Exception) { if (accepts() && currentId == id) error = t.message ?: "手势库操作失败" }
            finally { busy = false }
        }
    }
    fun deleteGestureWithUndo() {
        if (!accepts() || busy || currentId != id) return
        val label = metadata?.name?.ifBlank { "手势" } ?: "手势"
        if (undo != null) {
            if (id !in pendingDeletedGestureIds) pendingDeletedGestureIds.add(id)
            back()
            undo.showUndo(
                message = "已删除「$label」",
                onUndo = { pendingDeletedGestureIds.remove(id) },
                onCommit = {
                    pendingDeletedGestureIds.remove(id)
                    vm.work { vm.repo.deleteGesture(id) }
                },
            )
        } else {
            busy = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { vm.repo.deleteGesture(id) }
                    if (accepts() && currentId == id) back()
                } catch (t: CancellationException) { throw t }
                catch (t: Exception) { if (accepts() && currentId == id) error = t.message ?: "手势库操作失败" }
                finally { busy = false }
            }
        }
    }
    val grouped = remember(paths) { paths.groupBy { it.geometry }.entries.toList() }
    PageList(metadata?.name ?: "手势", back, actions = {
        EditorIcon("Edit", "重命名手势", enabled = metadata != null && !busy) { if (accepts()) metadata?.let { name = it.name; renaming = true } }
        EditorIcon("Delete", "删除手势", enabled = metadata != null && !busy) { deleteGestureWithUndo() }
    }, overlay = {
        FormDialog(show = renaming && active, title = "重命名手势", scrollHeader = true, onDismissRequest = { if (!busy) renaming = false }) {
            val dialogAccepts = gestureInteraction(renaming && active)
            FormDialogBody(actions = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("取消", { if (dialogAccepts() && !busy) renaming = false }, Modifier.weight(1f), enabled = !busy)
                    HukoriDialogButton("确定", { if (dialogAccepts()) renameGesture() }, Modifier.weight(1f),
                        enabled = !busy && name.isNotBlank() && name.trim().length <= 128, primary = true)
                }
            }) {
                EditorField("名称", name) { if (dialogAccepts() && !busy) name = it }
                HukoriReveal(error.isNotBlank(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error, true) }
            }
        }
    }) {
        item(key = "gesture_detail_hint") { HintText("仅预览轨迹，不执行触摸。预览经过有界抽样；多指和跨方向原始数据保留在手势文件中。") }
        val detailStatus = when {
            error.isNotBlank() && !renaming -> "error"
            metadata != null -> "meta"
            showLoading -> "loading"
            else -> "none"
        }
        if (detailStatus != "none") {
            item(key = "gesture_detail_status") {
                HukoriFormSwap(detailStatus, animateHeight = false) { mode ->
                    when (mode) {
                        "loading" -> LoadingPlaceholder()
                        "error" -> HintText(error, true)
                        "meta" -> metadata?.let { m ->
                            FormPreferences {
                                BasicComponent(title = "手势 ID", summary = m.id)
                                BasicComponent(title = "录制信息", summary = "${m.durationMs} ms / ${m.samples} 个采样帧 / ${m.segments} 段\n结束原因：${m.reason}" + if (m.truncated) " / 已截断" else "")
                            }
                        }
                    }
                }
            }
        }
        items(grouped, key = { "${it.key.width}:${it.key.height}:${it.key.rotation}" }) { entry ->
            val color = MiuixTheme.colorScheme.primary
            GroupCard(Modifier.animateItem()) {
                MetaText("${entry.key.width} × ${entry.key.height} / ${entry.key.rotation * 90}°")
                Canvas(Modifier.fillMaxWidth().height(240.dp)) {
                    val scale = minOf(size.width / entry.key.width, size.height / entry.key.height)
                    val ox = (size.width - entry.key.width * scale) / 2; val oy = (size.height - entry.key.height * scale) / 2
                    entry.value.forEach { path ->
                        for (index in 1 until path.points.size) {
                            val a = path.points[index - 1]; val b = path.points[index]
                            drawLine(color, Offset(ox + a.first * scale, oy + a.second * scale), Offset(ox + b.first * scale, oy + b.second * scale), 3f)
                        }
                        path.points.firstOrNull()?.let { drawCircle(color, 4f, Offset(ox + it.first * scale, oy + it.second * scale)) }
                    }
                }
            }
        }
        item {
            HukoriFormSwap(usage) { shown ->
                HintText(if (shown.isEmpty()) "没有发现静态指令引用；动态 ID 引用无法预先确定。"
                    else "引用此手势的指令：\n" + shown.joinToString("\n") + "\n动态 ID 引用无法预先确定。")
            }
        }
    }
}

@Composable internal fun GestureShareDialog(vm: HukoriViewModel) {
    val request by vm.repo.gestureShareRequest.collectAsState()
    var mounted by remember { mutableStateOf(false) }
    if (request != null) mounted = true
    if (!mounted) return
    val shown = rememberPopupSnapshot(request != null, request)
    val context = LocalContext.current
    var rows by remember(shown) { mutableStateOf<List<GestureMetadata>>(emptyList()) }
    var selected by remember(shown) { mutableStateOf<Set<String>>(emptySet()) }
    var error by remember(shown) { mutableStateOf("") }
    var busy by remember(shown) { mutableStateOf(false) }
    var loading by remember(shown) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(request)
    val accepts = gestureInteraction()
    LaunchedEffect(request) {
        val r = request ?: return@LaunchedEffect
        loading = true
        try { val loaded = withContext(Dispatchers.IO) { vm.repo.gestures() }; if (latest === r) rows = loaded }
        catch (t: CancellationException) { throw t }
        catch (t: Exception) { if (latest === r) error = t.message ?: "无法读取手势库" }
        finally { if (latest === r) loading = false }
    }
    fun dismiss() { if (!busy && shown != null) vm.repo.gestureShareRequest.compareAndSet(shown, null) }
    FormDialog(show = request != null, title = "分享手势依赖", scrollHeader = true, onDismissRequest = ::dismiss, onDismissFinished = { if (latest == null) mounted = false }) {
        val dialogAccepts = gestureInteraction(request != null && request === shown)
        FormDialogBody(actions = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton("取消", { if (dialogAccepts()) dismiss() }, Modifier.weight(1f), enabled = !busy)
                TextButton("确定", {
                    val r = shown
                    if (r != null && latest === r && dialogAccepts() && !busy) {
                        val chosen = selected
                        busy = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { ShareActions.share(context, r.rules, r.collections, r.components, chosen, true) }
                                vm.repo.gestureShareRequest.compareAndSet(r, null)
                            } catch (t: CancellationException) { throw t }
                            catch (t: Exception) { if (accepts() && latest === r) error = t.message ?: "分享失败" }
                            finally { busy = false }
                        }
                    }
                }, Modifier.weight(1f), enabled = !busy && !loading, colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }) {
            HintText("这些手势 ID 由运行时引用决定。可补选希望携带的手势；不执行表达式，也不会自动打包整个私有手势库。未补选的依赖需在接收端自行准备。")
            MetaText(shown?.dependencies?.dynamic.orEmpty().joinToString("\n"))
            HukoriFormSwap(loading) { pending ->
                if (pending) LoadingPlaceholder() else FormPreferences {
                    MultiChoice(rows.associate { it.id to it.name }, selected, "补充携带的手势") { if (dialogAccepts() && !busy) selected = it }
                }
            }
            HukoriReveal(error.isNotBlank(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error, true) }
        }
    }
}
