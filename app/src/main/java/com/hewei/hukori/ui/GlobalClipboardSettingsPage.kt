package com.hewei.hukori.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hewei.hukori.dialog.ClipboardHistoryUiState
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun GlobalClipboardSettingsPage(vm: HukoriViewModel, back: () -> Unit) {
    val state = rememberClipboardHistory(vm, statsOnly = true)
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    var picker by rememberSaveable { mutableStateOf(false) }
    if (state != null && picker) {
        ClipboardIgnoredApplications(vm, state) { picker = false }
        return
    }
    fun configure(update: (GlobalClipboardSettings) -> GlobalClipboardSettings) {
        if (!alive || !active || picker || state == null || !state.interactive || state.busy) return
        val current = state.reply?.settings ?: return
        state.configure(update(current))
    }
    val config = state?.reply?.settings
    val sets by vm.repo.applicationSets.collectAsState()
    PageList("剪贴板设置", back) {
        if (state == null) item { HintText("系统运行服务尚未连接。", true) }
        else if (config == null) item { if (state.error.isNotEmpty()) HintText(state.error, true) else LoadingPlaceholder() }
        else {
            item { FormPreferences {
                FormSwitchPreference("后台自动采集", config.autoCapture, onCheckedChange = { value -> configure { it.copy(autoCapture = value) } }, enabled = !state.busy)
                FormSwitchPreference("自动去重", config.automaticDeduplication, onCheckedChange = { value -> configure { it.copy(automaticDeduplication = value) } }, enabled = !state.busy)
                FormSwitchPreference("重复时更新并上浮", config.duplicateMovesToTop, onCheckedChange = { value -> configure { it.copy(duplicateMovesToTop = value) } }, enabled = !state.busy)
                ClipboardSettingChoice("普通历史上限", GlobalClipboardSettings.RETENTION_LIMITS.associateWith { "$it 条" }, config.retentionLimit, !state.busy) { value ->
                    configure { it.copy(retentionLimit = value) }
                }
            } }
            item { HintText("置顶内容独立保留，最多 100 条。关闭自动采集不影响已保存的历史与指令使用剪贴板变化触发器。") }
            item { FormPreferences {
                FormSwitchPreference("保存图片历史", config.captureImages, onCheckedChange = { value -> configure { it.copy(captureImages = value) } }, enabled = !state.busy)
                ClipboardSettingChoice("图片缓存上限", GlobalClipboardSettings.IMAGE_CACHE_LIMITS.associateWith { "${it / 1024 / 1024} MB" }, config.imageCacheBytes, !state.busy) { value ->
                    configure { it.copy(imageCacheBytes = value) }
                }
                FormSwitchPreference("记录敏感内容", config.recordSensitive, onCheckedChange = { value -> configure { it.copy(recordSensitive = value) } }, enabled = !state.busy)
                PreferenceSurface { ArrowPreference(title = "忽略应用", summary = "已选择 ${config.ignoredPackages.size} 个应用", enabled = !state.busy, onClick = { if (alive && active && state.interactive && !state.busy) picker = true }) }
                MultiChoice((ApplicationSetCapabilities.builtins.map { it.id to it.name } + sets.sets.map { it.id to it.name }).toMap(),
                    config.ignoredApplicationSetIds, title = "忽略应用集", enabled = !state.busy) { value ->
                    configure { it.copy(ignoredApplicationSetIds = value) }
                }
            } }
            item { HintText("默认忽略系统标记的敏感内容。忽略规则按真实写入应用匹配。") }
            item { FormPreferences {
                ClipboardSettingChoice("单击条目", mapOf("PASTE_AND_CLOSE" to "粘贴并关闭", "COPY_AND_CLOSE" to "复制并关闭", "PASTE_KEEP_OPEN" to "粘贴后保持打开"), config.defaultClickAction, !state.busy) { value ->
                    configure { it.copy(defaultClickAction = value) }
                }
                ClipboardSettingChoice("面板默认高度", listOf(45, 55, 65).associateWith { "$it%" }, config.heightPercent, !state.busy) { value -> configure { it.copy(heightPercent = value) } }
                FormSwitchPreference("默认防截屏", config.capture == "SECURE", onCheckedChange = { value -> configure { it.copy(capture = if (value) "SECURE" else "NORMAL") } }, enabled = !state.busy)
                FormSwitchPreference("自身回写也触发剪贴板变化", config.emitSelfWrites, onCheckedChange = { value -> configure { it.copy(emitSelfWrites = value) } }, enabled = !state.busy)
            } }
            if (state.error.isNotEmpty()) item { HintText(state.error, true) }
        }
    }
}

@Composable private fun <T> ClipboardSettingChoice(title: String, options: Map<T, String>, value: T, enabled: Boolean, change: (T) -> Unit) {
    val active by rememberUpdatedState(enabled && LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val update by rememberUpdatedState(change)
    PreferenceSurface {
        HukoriDropdownPreference(title, listOf(DropdownEntry(options.map { (key, text) ->
            DropdownItem(text = text, selected = key == value, onClick = { if (alive && active) update(key) })
        })), enabled = enabled)
    }
}

/** Independent selection draft; confirmation changes only this settings field. */
@Composable private fun ClipboardIgnoredApplications(vm: HukoriViewModel, state: ClipboardHistoryUiState, back: () -> Unit) {
    val initial = remember { state.reply?.settings?.ignoredPackages.orEmpty() }
    var selected by rememberSaveable { mutableStateOf(initial.toList()) }
    var query by rememberSaveable { mutableStateOf("") }
    var discard by remember { mutableStateOf(false) }
    val profile = rememberPickerProfile(vm)
    val profileMatches = profile.selected?.userId == state.port.userId
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current && profileMatches)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun acceptsInput() = alive && active && state.interactive && !state.busy
    val catalog = rememberProfileCatalog(vm, profile, active)
    val visible = rememberApplicationSearch(vm, catalog, com.hewei.hukori.store.SearchIndex.fold(query), active, profile.selected)
    fun leave() { if (!acceptsInput()) return; if (selected.toSet() == initial) back() else discard = true }
    BackHandler(active) { leave() }
    SearchPage("忽略应用", query, { if (acceptsInput()) query = it }, searchLabel = "搜索应用或包名", back = ::leave, actions = {
        TopBarIconButton(icon = AppSymbols.Ok, contentDescription = "确定选择", enabled = !state.busy && active, onClick = {
            val current = state.reply?.settings
            if (acceptsInput() && current != null) {
                state.configure(current.copy(ignoredPackages = selected.toSet())) { if (alive && active) back() }
            }
        })
    }) { padding, _ ->
        androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(
            start = 12.dp, end = 12.dp, top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding())) {
            items(visible, key = { it.application.packageName }) { entry ->
                val pkg = entry.application.packageName
                ApplicationSelectCardRow(entry.application.label, pkg, pkg in selected, active, { checked ->
                    if (!acceptsInput()) return@ApplicationSelectCardRow
                    selected = if (checked) (selected + pkg).distinct().take(256) else selected - pkg
                })
            }
        }
        FormOverlayDialog(show = discard, title = "放弃修改？", summary = "未确认的应用选择会被丢弃。", onDismissRequest = { if (acceptsInput()) discard = false }) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HukoriDialogButton("继续编辑", { if (acceptsInput()) discard = false }, Modifier.weight(1f))
                HukoriDialogButton("放弃修改", { if (acceptsInput()) back() }, Modifier.weight(1f), destructive = true)
            }
        }
    }
}
