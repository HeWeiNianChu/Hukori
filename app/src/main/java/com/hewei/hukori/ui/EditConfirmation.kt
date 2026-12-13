package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.triggerInstances
import com.hewei.hukori.ui.design.HukoriDialogButton
import com.hewei.hukori.ui.design.rememberPopupAction
import top.yukonga.miuix.kmp.basic.*

@Composable internal fun UnsavedEditDialog(show: Boolean, dismiss: () -> Unit, save: () -> Unit, discard: () -> Unit) {
    val action = rememberPopupAction(show)
    fun cancel() { action.execute(dismiss) }
    FormOverlayDialog(show = show, title = "保存更改？", summary = "本次修改尚未保存。", onDismissRequest = ::cancel,
        onDismissFinished = action::finish) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HukoriDialogButton("放弃", { if (action.execute(discard)) dismiss() }, enabled = !action.pending, destructive = true, modifier = Modifier.weight(1f))
                HukoriDialogButton("保存", { if (action.execute(save)) dismiss() }, enabled = !action.pending, primary = true, modifier = Modifier.weight(1f))
            }
            HukoriDialogButton("继续编辑", ::cancel, Modifier.fillMaxWidth(), enabled = !action.pending)
        }
    }
}
private fun formatRecoverySummary(recovery: com.hewei.hukori.data.CommandRecovery?): String {
    if (recovery == null) return "上次编辑留下了恢复副本。恢复后仍需明确保存。"
    val timeText = recovery.savedAt.takeIf { it > 0L }?.let { ts ->
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ts))
    }
    val base = recovery.baseline
    val work = recovery.working
    val changes = buildList {
        if (work.name != base.name) add("标题")
        if (work.description != base.description) add("描述")
        if (work.triggerInstances() != base.triggerInstances()) add("触发器(${work.triggerInstances().size})")
        if (work.conditions != base.conditions) add("条件(${work.conditions.size})")
        if (work.actions != base.actions) add("动作(${work.actions.size})")
        if (recovery.nodes.isNotEmpty()) add("脚本(${recovery.nodes.size})")
    }
    val detail = buildList {
        timeText?.let { add("保存于 $it") }
        if (changes.isNotEmpty()) add("改动：${changes.joinToString("、")}")
    }.joinToString(" / ")
    return if (detail.isNotEmpty()) {
        "上次编辑留下了恢复副本（$detail）。恢复后仍需明确保存。"
    } else {
        "上次编辑留下了恢复副本。恢复后仍需明确保存。"
    }
}

@Composable internal fun RecoveryDialog(
    show: Boolean,
    restore: () -> Unit,
    discard: () -> Unit,
    recovery: com.hewei.hukori.data.CommandRecovery? = null,
    onDismiss: (() -> Unit)? = null,
) {
    var hiding by remember { mutableStateOf(false) }
    val action = rememberPopupAction(show && !hiding)
    LaunchedEffect(show) { if (!show) hiding = false }
    val summary = remember(recovery) { formatRecoverySummary(recovery) }
    FormOverlayDialog(
        show = show && !hiding,
        title = "恢复未保存的编辑？",
        summary = summary,
        onDismissRequest = {
            if (onDismiss != null && action.execute(onDismiss)) hiding = true
        },
        onDismissFinished = action::finish,
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HukoriDialogButton("放弃", { if (action.execute(discard)) hiding = true }, enabled = !action.pending, destructive = true, modifier = Modifier.weight(1f))
            HukoriDialogButton("恢复", { if (action.execute(restore)) hiding = true }, enabled = !action.pending, primary = true, modifier = Modifier.weight(1f))
        }
    }
}

@Composable internal fun CommandEditHost(repo: com.hewei.hukori.data.Repository, key: String,
    back: () -> Unit, content: @Composable () -> Unit) {
    var ready by remember(key) { mutableStateOf(repo.edits.find(key) != null) }
    var error by remember(key) { mutableStateOf("") }
    LaunchedEffect(key) {
        try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { repo.edits.obtain(key) }; ready = true }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (failure: Exception) { error = failure.message ?: "无法读取指令" }
    }
    if (ready) content() else PageList("编辑指令", back) { item { if(error.isNotBlank())HintText(error,true)else LoadingPlaceholder() } }
}
