package com.hewei.hukori.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*

@Composable internal fun NotificationHidingPage(vm: HukoriViewModel, back: () -> Unit) {
    val runtime by vm.repo.runtime.collectAsState()
    val commands by vm.repo.snapshot.collectAsState()
    val commandNames = remember(commands.rules) { commands.rules.associate { it.id to it.name } }
    var listing by remember(runtime) { mutableStateOf<NotificationHideListing?>(null) }
    var revision by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var showLoading by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf("") }
    // Null closes the confirmation; empty identifies "restore all". No mutation until confirmation.
    var restoring by remember(runtime) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var alive by remember { mutableStateOf(true) }
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    val latestRuntime by rememberUpdatedState(runtime)
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun acceptsInput() = alive && active
    LaunchedEffect(loading) {
        if (loading) {
            delay(150)
            showLoading = true
        } else {
            showLoading = false
        }
    }

    LaunchedEffect(runtime, revision, active) {
        if (!acceptsInput()) return@LaunchedEffect
        val selected = runtime
        loading = true
        try {
            val result = withContext(Dispatchers.IO) { vm.repo.notificationHideRules(requireNotNull(selected) { "系统运行时未连接" }) }
            if (acceptsInput() && latestRuntime === selected) { listing = result; failure = "" }
        }
        catch (t: CancellationException) { throw t }
        catch (t: Exception) { if (acceptsInput() && latestRuntime === selected) failure = t.message ?: "隐藏规则读取失败" }
        finally { if (alive && latestRuntime === selected) loading = false }
    }
    PageList("通知隐藏管理", { if (acceptsInput()) back() }, actions = {
        EditorIcon("Refresh", "刷新隐藏规则", enabled = !loading && !busy) { if (acceptsInput()) revision++ }
        EditorIcon("Undo", "恢复全部通知", enabled = !loading && !busy && listing?.rules?.isNotEmpty() == true) { if (acceptsInput()) restoring = "" }
    }, overlay = {
        ConfirmDialog(restoring != null && active, "恢复通知显示", if (restoring.isNullOrEmpty()) "解除当前用户的全部隐藏规则，只恢复仍有效的通知。"
            else "解除此隐藏规则。仍匹配其他规则的通知会继续隐藏。", { restoring = null }) {
            val id = restoring
            val selected = runtime
            if (acceptsInput() && id != null && !busy && selected != null) {
                restoring = null; busy = true
                scope.launch {
                    try {
                        val result = withContext(Dispatchers.IO) { vm.repo.restoreNotificationHide(id, id.isEmpty(), selected) }
                        if (acceptsInput() && latestRuntime === selected) { vm.notice.value = result; revision++ }
                    } catch (t: CancellationException) { throw t }
                    catch (t: Exception) { if (acceptsInput() && latestRuntime === selected) failure = t.message ?: "恢复结果尚未确认，请刷新规则" }
                    finally { if (alive) busy = false }
                }
            }
        }
    }) {
        item(key = "notification_hiding_hint") {
            HintText("临时规则在手机重启后失效，持久规则会重新生效。停用或删除原指令不会解除隐藏；恢复时不重复提醒。")
        }
        val message = listOfNotNull(failure.takeIf(String::isNotBlank), listing?.failure).distinct().joinToString("\n")
        val statusMode = when {
            message.isNotBlank() -> "error"
            showLoading && listing == null -> "loading"
            !loading && listing?.rules?.isEmpty() == true -> "empty"
            else -> "none"
        }
        if (statusMode != "none") {
            item(key = "notification_hiding_status") {
                HukoriFormSwap(statusMode, animateHeight = false) { mode ->
                    when (mode) {
                        "loading" -> LoadingPlaceholder()
                        "error" -> HintText(message, true)
                        "empty" -> FormPreferences { BasicComponent(title = "当前没有隐藏规则") }
                    }
                }
            }
        }
        items(listing?.rules.orEmpty(), key = { "${it.user}:${it.id}" }) { rule ->
            FormPreferences(Modifier.animateItem()) {
                BasicComponent(title = rule.id, summary = buildString {
                    append(if (rule.persistent) "重启后继续隐藏" else "仅本次开机")
                    append(if (rule.silence) " / 禁止声音与振动" else " / 保持原提醒设置")
                    val filters = NotificationHiding.filterKeys.mapNotNull { key -> rule.filters[key]?.takeIf(String::isNotBlank)?.let { "${mapOf("packageName" to "应用包名", "key" to "通知标识", "notificationId" to "通知 ID", "tag" to "标签", "channelId" to "渠道", "title" to "标题", "text" to "正文").getValue(key)}: ${it.take(160)}" } }
                    val source = rule.commandId
                    append("\n来源指令：")
                    append(if (source.isEmpty()) "旧规则未记录来源" else commandNames[source] ?: "已删除或不在当前列表（$source）")
                    append("\n"); append(if (filters.isEmpty()) "全部通知" else filters.joinToString("\n"))
                }, endActions = { EditorIcon("Undo", "恢复此规则的通知", enabled = !busy && !loading) { if (acceptsInput()) restoring = rule.id } })
            }
        }
    }
}
