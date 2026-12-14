package com.hewei.hukori.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import java.io.File

@Composable internal fun DownloadManagerPage(vm: HukoriViewModel, back: () -> Unit, open: (Route) -> Unit, taskId: String = "") {
    val manager = vm.downloads
    val listing by manager.state.collectAsState()
    val pendingForgetIds by vm.pendingForgetDownloadIds.collectAsState()
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val alive=remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(Unit) { onDispose { alive.set(false) } }
    fun accepts()=active && alive.get()
    val lifecycle = LocalLifecycleOwner.current
    val context = LocalContext.current
    val undo = LocalHukoriUndo.current
    var cancel by remember { mutableStateOf<HukoriDownloadTaskSnapshot?>(null) }
    var showLoading by remember { mutableStateOf(false) }
    var showBackgroundNote by rememberSaveable { mutableStateOf(false) }
    val noteDisclosure = rememberHukoriDisclosureState(showBackgroundNote, HukoriDisclosureScene.InlineHelp)
    LaunchedEffect(listing.loading) {
        if (listing.loading) {
            delay(150)
            showLoading = true
        } else {
            showLoading = false
        }
    }
    var committedForgetIds by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(listing.tasks, committedForgetIds) {
        if (committedForgetIds.isEmpty()) return@LaunchedEffect
        val remainingIds = listing.tasks.map { it.id }.toSet()
        val vanished = committedForgetIds.filterNot { it in remainingIds }.toSet()
        if (vanished.isNotEmpty()) {
            committedForgetIds = committedForgetIds - vanished
            vm.pendingForgetDownloadIds.value = vm.pendingForgetDownloadIds.value - vanished
        }
    }
    fun forgetWithUndo(targets: List<HukoriDownloadTaskSnapshot>, label: String) {
        val ids = targets.map { it.id }.toSet()
        if (ids.isEmpty()) return
        if (undo != null) {
            vm.pendingForgetDownloadIds.value = vm.pendingForgetDownloadIds.value + ids
            if (taskId.isNotBlank()) back()
            undo.showUndo(
                message = label,
                onUndo = {
                    committedForgetIds = committedForgetIds - ids
                    vm.pendingForgetDownloadIds.value = vm.pendingForgetDownloadIds.value - ids
                },
                onCommit = {
                    committedForgetIds = committedForgetIds + ids
                    ids.forEach { manager.command(it, HukoriDownloadOperation.FORGET) }
                },
            )
        } else {
            if (taskId.isNotBlank()) back()
            ids.forEach { manager.command(it, HukoriDownloadOperation.FORGET) }
        }
    }
    LaunchedEffect(lifecycle, active) {
        if (active) lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val lease = manager.observe()
            try { awaitCancellation() } finally { lease.close() }
        }
    }
    fun copy(value: String, label: String = "已复制") {
        if (!accepts()) return
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("下载任务", value))
        vm.postNotice(label)
    }
    fun resolveContentUri(task: HukoriDownloadTaskSnapshot): Pair<Uri?, String?> {
        task.uri?.takeIf { it.isNotBlank() }?.let { raw ->
            val parsed = runCatching { Uri.parse(raw) }.getOrNull()
            if (parsed != null) return parsed to null
        }
        val filePath = task.path?.takeIf { it.isNotBlank() } ?: return null to "任务未记录本地文件路径"
        val file = File(filePath)
        if (!file.exists()) return null to "文件不存在或已被移除"
        return runCatching { FileProvider.getUriForFile(context, "${context.packageName}.share", file) }
            .fold(
                onSuccess = { it to null },
                onFailure = { null to "文件位于受限外部目录，请前往文件管理器打开：${file.parent ?: filePath}" },
            )
    }
    fun openFile(task: HukoriDownloadTaskSnapshot) {
        val (uri, reason) = resolveContentUri(task)
        if (uri == null) {
            vm.postNotice(reason ?: "无法访问该文件")
            return
        }
        val mime = context.contentResolver.getType(uri) ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(Intent.createChooser(intent, "打开文件").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { vm.postNotice("没有可打开此文件的应用") }
    }
    fun shareFile(task: HukoriDownloadTaskSnapshot) {
        val (uri, reason) = resolveContentUri(task)
        if (uri == null) {
            vm.postNotice(reason ?: "无法访问该文件")
            return
        }
        val mime = context.contentResolver.getType(uri) ?: "*/*"
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { context.startActivity(Intent.createChooser(intent, "分享文件").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { vm.postNotice("无法分享此文件") }
    }

    val visibleTasks = remember(listing.tasks, pendingForgetIds) {
        if (pendingForgetIds.isEmpty()) listing.tasks else listing.tasks.filterNot { it.id in pendingForgetIds }
    }
    val completedTasks = remember(visibleTasks) { visibleTasks.filter { it.state.terminal } }

    PageList(if (taskId.isBlank()) "下载管理" else "下载详情", back, actions = {
        if (taskId.isBlank() && completedTasks.isNotEmpty()) {
            TopBarIconButton(
                onClick = {
                    if (accepts()) forgetWithUndo(completedTasks, "已清除 ${completedTasks.size} 条已结束记录")
                },
                icon = AppSymbols.Clear,
                contentDescription = "清除已完成",
                enabled = active && listing.connected,
            )
        }
        EditorIcon("Refresh", "重新连接下载管理", enabled = active) { if(accepts())manager.reconnect() }
    }, overlay = {
        ConfirmDialog(cancel != null && active, "取消下载", "停止此任务并清理本任务的未发布暂存文件；不会删除已经发布的文件。", { cancel = null }) {
            if(accepts())cancel?.let { manager.command(it.id, HukoriDownloadOperation.CANCEL) }; cancel = null
        }
    }) {
        if (taskId.isBlank()) {
            val statusMode = when {
                listing.error.isNotBlank() -> "error"
                showLoading && visibleTasks.isEmpty() -> "loading"
                !listing.loading && visibleTasks.isEmpty() -> "empty"
                else -> "none"
            }
            if (statusMode != "none") {
                item(key = "download_status") {
                    HukoriFormSwap(statusMode, animateHeight = false) { mode ->
                        when (mode) {
                            "loading" -> LoadingPlaceholder()
                            "error" -> HintText(listing.error, true)
                            "empty" -> EmptyState("没有下载任务", "在指令中添加「下载文件」动作即可创建任务", AppSymbols.Download)
                        }
                    }
                }
            }
            items(visibleTasks, key = { it.id }) { task ->
                val running = task.state in setOf(HukoriDownloadState.QUEUED, HukoriDownloadState.RUNNING, HukoriDownloadState.VERIFYING, HukoriDownloadState.PUBLISHING)
                val editable = task.state !in setOf(HukoriDownloadState.COMPLETED, HukoriDownloadState.CANCELLED)
                val canControl = listing.connected && task.id !in listing.pending
                val fraction = downloadProgressFraction(task)
                val percentText = fraction?.let { "${(it * 100).toInt()}%" }
                Card(
                    modifier = Modifier.animateItem().fillMaxWidth(),
                    insideMargin = PaddingValues(14.dp),
                    pressFeedbackType = PressFeedbackType.Sink,
                    onClick = { if (accepts()) open(Route.DownloadTask(task.id)) },
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(task.name.ifBlank { task.id }, style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val sizeLine = buildString {
                                append(task.state.label)
                                if (percentText != null) append(" / $percentText")
                                append(" / ${downloadBytes(task.downloadedBytes)}")
                                if (task.totalBytes >= 0) append(" / ${downloadBytes(task.totalBytes)}")
                            }
                            MetaText(sizeLine, error = task.state == HukoriDownloadState.FAILED)
                        }
                        if (editable) {
                            IconButton(
                                onClick = {
                                    if (accepts()) manager.command(task.id, if (running) HukoriDownloadOperation.PAUSE else HukoriDownloadOperation.RESUME)
                                },
                                enabled = canControl,
                            ) {
                                Icon(
                                    imageVector = if (running) AppSymbols.Pause else AppSymbols.Play,
                                    contentDescription = if (running) "暂停下载" else "继续下载",
                                    modifier = Modifier.size(22.dp),
                                    tint = MiuixTheme.colorScheme.primary,
                                )
                            }
                        } else {
                            Icon(AppSymbols.ChevronForward, null, Modifier.size(18.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
                        }
                    }
                    if (running || (editable && fraction != null)) {
                        Spacer(Modifier.height(10.dp))
                        if (fraction != null) {
                            LinearProgressIndicator(progress = fraction, modifier = Modifier.fillMaxWidth())
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
            item(key = "download_background_note") {
                Column(Modifier.fillMaxWidth()) {
                    DisclosureHeading(
                        title = "后台下载说明",
                        state = noteDisclosure,
                        onToggle = { showBackgroundNote = !showBackgroundNote },
                    )
                    HukoriReveal(noteDisclosure) {
                        HintText("下载进度由真实任务事件实时更新。后台任务由系统按电量与网络策略调度；手动恢复优先使用用户发起的数据传输作业，原身份或网络不可用时不会静默切换身份。")
                    }
                }
            }
        } else {
            val task = visibleTasks.firstOrNull { it.id == taskId }
            val detailStatus = when {
                listing.error.isNotBlank() -> "error"
                showLoading && task == null -> "loading"
                !listing.loading && task == null -> "missing"
                else -> "none"
            }
            if (detailStatus != "none") {
                item(key = "download_detail_status") {
                    HukoriFormSwap(detailStatus, animateHeight = false) { mode ->
                        when (mode) {
                            "loading" -> LoadingPlaceholder()
                            "error" -> HintText(listing.error, true)
                            "missing" -> HintText("当前用户没有此下载任务", true)
                        }
                    }
                }
            }
            item {
                val shown=rememberPopupSnapshot(task!=null,task)
                HukoriReveal(task!=null,scene=HukoriDisclosureScene.FormSection) {
                    if(shown!=null)DownloadDetails(shown,listing,
                        copy={ value, label -> copy(value, label) },
                        openFile={ if(accepts())openFile(shown) },
                        shareFile={ if(accepts())shareFile(shown) },
                        pause={ if(accepts())manager.command(shown.id,HukoriDownloadOperation.PAUSE) },
                        resume={ if(accepts())manager.command(shown.id,HukoriDownloadOperation.RESUME) },
                        cancel={ if(accepts())cancel=shown },
                        forget={ if(accepts())forgetWithUndo(listOf(shown), "已移除「${shown.name.ifBlank { "下载记录" }}」记录") })
                }
            }
        }
    }
}

@Composable private fun DownloadDetails(
    task: HukoriDownloadTaskSnapshot,
    listing: com.hewei.hukori.data.HukoriDownloadListing,
    copy: (String, String) -> Unit,
    openFile: () -> Unit,
    shareFile: () -> Unit,
    pause: () -> Unit,
    resume: () -> Unit,
    cancel: () -> Unit,
    forget: () -> Unit,
) {
    val active by rememberUpdatedState(LocalHukoriContentActive.current)
    val alive=remember { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(Unit) { onDispose { alive.set(false) } }
    fun accepts()=active && alive.get()
    val running = task.state in setOf(HukoriDownloadState.QUEUED, HukoriDownloadState.RUNNING, HukoriDownloadState.VERIFYING, HukoriDownloadState.PUBLISHING)
    val editable = task.state !in setOf(HukoriDownloadState.COMPLETED, HukoriDownloadState.CANCELLED)
    val enabled = listing.connected && task.id !in listing.pending
    val fraction = downloadProgressFraction(task)
    val percentLabel = fraction?.let { "${(it * 100).toInt()}%" }
    FormBlocks {
        GroupCard {
            Text(task.name.ifBlank { "下载文件" }, style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            MetaText(
                buildString {
                    append(task.state.label)
                    if (percentLabel != null) append(" / $percentLabel")
                    append(" / ${downloadBytes(task.downloadedBytes)}")
                    if (task.totalBytes >= 0) append(" / ${downloadBytes(task.totalBytes)}")
                },
                error = task.state == HukoriDownloadState.FAILED,
            )
            if (running || fraction != null) {
                Spacer(Modifier.height(10.dp))
                if (fraction != null) LinearProgressIndicator(progress = fraction, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
        FormPreferences {
            BasicComponent(title = "网络身份", summary = task.networkIdentity.label)
            BasicComponent(title = "保存身份", summary = task.savingIdentity.label)
            BasicComponent(title = "已下载 / 总大小", summary = "${downloadBytes(task.downloadedBytes)} / ${if (task.totalBytes >= 0) downloadBytes(task.totalBytes) else "未知"}")
        }
        HukoriFormSwap(Triple(task.state.terminal, running, editable)) { (terminal, isActive, canChange) ->
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (task.state == HukoriDownloadState.COMPLETED && (!task.uri.isNullOrBlank() || !task.path.isNullOrBlank())) {
                    TextButton("打开文件", { if (accepts()) openFile() }, colors = ButtonDefaults.textButtonColorsPrimary())
                    TextButton("分享文件", { if (accepts()) shareFile() })
                }
                if (isActive) TextButton("暂停", { if (accepts()) pause() }, enabled = enabled)
                else if (canChange) TextButton("继续下载", { if (accepts()) resume() }, enabled = enabled, colors = ButtonDefaults.textButtonColorsPrimary())
                if (canChange) TextButton("取消下载", { if (accepts()) cancel() }, enabled = enabled)
                if (terminal) TextButton("移除记录", { if (accepts()) forget() }, enabled = enabled)
                TextButton("复制任务 ID", { if (accepts()) copy(task.id, "已复制任务 ID") })
            }
        }
        HintText("任务 ID：${task.id}")
        HukoriReveal(task.error != null, scene = HukoriDisclosureScene.ValidationMessage) { HintText("${task.error?.code.orEmpty()} / ${task.error?.message.orEmpty()}", true) }
        HukoriReveal(task.state == HukoriDownloadState.COMPLETED, scene = HukoriDisclosureScene.FormSection) { FormBlocks {
            FormPreferences {
                task.uri?.let { uri ->
                    BasicComponent(
                        title = "文件 URI",
                        summary = uri,
                        onClick = { if (accepts()) copy(uri, "已复制文件 URI") },
                        endActions = { Icon(AppSymbols.Copy, "复制文件 URI", Modifier.size(20.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantActions) },
                    )
                }
                task.path?.let { path ->
                    BasicComponent(
                        title = "保存路径",
                        summary = path,
                        onClick = { if (accepts()) copy(path, "已复制保存路径") },
                        endActions = { Icon(AppSymbols.Copy, "复制保存路径", Modifier.size(20.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantActions) },
                    )
                }
                task.sha256?.let { hash ->
                    BasicComponent(
                        title = "SHA-256 校验值",
                        summary = hash,
                        onClick = { if (accepts()) copy(hash, "已复制 SHA-256") },
                        endActions = { Icon(AppSymbols.Copy, "复制 SHA-256", Modifier.size(20.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantActions) },
                    )
                }
            }
        } }
    }
}

private fun downloadProgressFraction(task: HukoriDownloadTaskSnapshot): Float? {
    if (task.state == HukoriDownloadState.COMPLETED) return 1f
    if (task.totalBytes <= 0L) return null
    return (task.downloadedBytes.toFloat() / task.totalBytes.toFloat()).coerceIn(0f, 1f)
}

private fun downloadBytes(value: Long): String = when {
    value < 1024 -> "$value B"
    value < 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.1f KiB", value / 1024.0)
    value < 1024L * 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.1f MiB", value / (1024.0 * 1024))
    else -> String.format(java.util.Locale.ROOT, "%.2f GiB", value / (1024.0 * 1024 * 1024))
}
