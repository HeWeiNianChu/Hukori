package com.hewei.hukori.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.animation.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.staggeredgrid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hewei.hukori.BuildConfig
import com.hewei.hukori.data.requiresSystemReloadConfirmation
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.overlay.*
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.libxposed.service.HookedTarget

@Composable private fun SettingsLeadingIcon(icon: ImageVector, tint: androidx.compose.ui.graphics.Color = MiuixTheme.colorScheme.onSurface) {
    Icon(icon, null, Modifier.padding(end = 14.dp).size(28.dp), tint = tint)
}

@Composable internal fun SettingsPage(vm: HukoriViewModel, open: (Route) -> Unit, reselectSignal: Int = 0) {
    val listState = rememberLazyListState()
    val state by vm.state.collectAsState()
    val connection by vm.repo.connection.collectAsState()
    val running by vm.executions.running.collectAsState()
    val records by vm.records.collectAsState()
    val clearedIds by vm.clearedRecordIds.collectAsState()
    val clearedCutoffs by vm.clearedLogCutoffs.collectAsState()
    val downloadListing by vm.downloads.state.collectAsState()
    val pendingForgetDownloads by vm.pendingForgetDownloadIds.collectAsState()
    LaunchedEffect(reselectSignal) {
        if (reselectSignal > 0) listState.animateScrollToItem(0)
    }
    val hookSummary = when {
        state.errors.isNotEmpty() -> "${state.errors.size} 项异常 / 点击查看详情"
        state.connected && state.systemUiConnected -> "Hook 已就绪 / ${state.hooks} 项已注册"
        state.connected -> "部分连接（SystemUI 未就绪） / ${state.hooks} 项"
        else -> "未连接 / 点击查看激活指引"
    }
    val hookIconTint = when {
        state.errors.isNotEmpty() -> MiuixTheme.colorScheme.error
        state.connected -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.onSurface
    }
    val visibleRecords = remember(records, clearedIds, clearedCutoffs) {
        val globalCutoff = clearedCutoffs[""] ?: 0L
        records.filter { rec ->
            rec.id !in clearedIds && (rec.status == RunStatus.RUNNING || rec.startedAt > maxOf(globalCutoff, clearedCutoffs[rec.ruleId] ?: 0L))
        }
    }
    val failedRecords = remember(visibleRecords) {
        visibleRecords.count { it.status == RunStatus.FAILED || it.status == RunStatus.TIMED_OUT || it.status == RunStatus.UNAVAILABLE }
    }
    val logSummary = when {
        running.isNotEmpty() -> "${running.size} 条运行中 / 共 ${visibleRecords.size} 条记录"
        failedRecords > 0 -> "$failedRecords 条失败或超时 / 共 ${visibleRecords.size} 条记录"
        visibleRecords.isNotEmpty() -> "共 ${visibleRecords.size} 条执行记录"
        else -> "执行结果、日志与错误"
    }
    val storageSummary = when (connection) {
        com.hewei.hukori.data.StoreConnectionState.CONNECTED -> "已连接系统存储 / 备份与数据管理"
        com.hewei.hukori.data.StoreConnectionState.CONNECTING -> "正在连接系统存储…"
        com.hewei.hukori.data.StoreConnectionState.READ_ONLY_RECOVERY -> "只读恢复模式 / 备份与数据管理"
        com.hewei.hukori.data.StoreConnectionState.SELECTION_REQUIRED -> "等待选择存储引擎"
        com.hewei.hukori.data.StoreConnectionState.INCOMPATIBLE -> "系统存储版本不兼容"
        com.hewei.hukori.data.StoreConnectionState.READ_ONLY_CACHE -> "离线只读缓存 / 连接、备份与数据管理"
    }
    val visibleDownloads = remember(downloadListing.tasks, pendingForgetDownloads) {
        if (pendingForgetDownloads.isEmpty()) downloadListing.tasks else downloadListing.tasks.filterNot { it.id in pendingForgetDownloads }
    }
    val activeDownloads = remember(visibleDownloads) { visibleDownloads.count { !it.state.terminal } }
    val downloadSummary = when {
        activeDownloads > 0 -> "$activeDownloads 个下载中 / 共 ${visibleDownloads.size} 个任务"
        visibleDownloads.isNotEmpty() -> "共 ${visibleDownloads.size} 个下载记录"
        else -> "任务进度 / 暂停 / 恢复 / 取消"
    }
    val clipboard = rememberClipboardHistory(vm, statsOnly = true)
    val clipboardSummary = clipboard?.reply?.let { value ->
        "共 ${value.totalCount} 条 / ${value.pinnedCount} 条置顶 / " +
            if (value.settings.autoCapture) "后台采集已开启" else "后台采集已关闭"
    } ?: "系统运行服务尚未连接"
    PageList("设置", listState = listState) {
        sectionTitle("界面与编辑")
        item { FormPreferences {
            ArrowPreference(title = "主题设置",summary = "浅色 / 深色预览、Monet 强调色与玻璃底栏",
                startAction = { SettingsLeadingIcon(AppSymbols.Theme) },onClick = { open(Route.Theme) })
            ArrowPreference(title = "编辑器设置",summary = "文字、缩进与快捷面板",
                startAction = { SettingsLeadingIcon(AppSymbols.Edit) },onClick = { open(Route.EditorSettings) })
        } }
        sectionTitle("运行与 Hook")
        item { FormPreferences {
            ArrowPreference(title = "Hook 管理",summary = hookSummary,
                startAction = { SettingsLeadingIcon(AppSymbols.Layers, tint = hookIconTint) },onClick = { open(Route.Hook) })
            ArrowPreference(title = "脚本执行环境",summary = "JavaScript / MVEL / Shell",
                startAction = { SettingsLeadingIcon(AppSymbols.Processor) },onClick = { open(Route.Engines) })
            ArrowPreference(title = "运行记录",summary = logSummary,
                startAction = { SettingsLeadingIcon(AppSymbols.Log, tint = if (failedRecords > 0) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurface) },onClick = { open(Route.Logs()) })
        } }
        sectionTitle("组件与数据")
        item { FormPreferences {
            ArrowPreference(title = "组件库",summary = "触发器、条件与动作 / 创建、复用和版本管理",
                startAction = { SettingsLeadingIcon(AppSymbols.Widget) },onClick = { open(Route.Capabilities()) })
            ArrowPreference(title = "应用集",summary = "管理预设与自定义应用分组",
                startAction = { SettingsLeadingIcon(AppSymbols.Apps) },onClick = { open(Route.ApplicationSetManager("settings-app-sets:${java.util.UUID.randomUUID()}")) })
            ArrowPreference(title = "全局变量",summary = "查看和管理共享变量",
                startAction = { SettingsLeadingIcon(AppSymbols.Data) },onClick = { open(Route.Variables) })
            ArrowPreference(title = "手势库",summary = "录制、轨迹预览与跨指令复用",
                startAction = { SettingsLeadingIcon(AppSymbols.Gesture) },onClick = { open(Route.Gestures) })
            ArrowPreference(title = "上下文菜单",summary = "自定义项目、全局顺序与应用覆盖",
                startAction = { SettingsLeadingIcon(AppSymbols.Menu) },onClick = { open(Route.ContextMenus()) })
            ArrowPreference(title = "全局剪贴板", summary = clipboardSummary,
                startAction = { SettingsLeadingIcon(AppSymbols.Paste) }, onClick = { open(Route.GlobalClipboard) })
            ArrowPreference(title = "指令节点剪贴板",summary = "本次会话复制的动作、条件与触发器",
                startAction = { SettingsLeadingIcon(AppSymbols.Paste) },onClick = { open(Route.Clipboard()) })
        } }
        sectionTitle("存储与系统")
        item { FormPreferences {
            ArrowPreference(title = "系统存储",summary = storageSummary,
                startAction = { SettingsLeadingIcon(AppSymbols.Backup) },onClick = { open(Route.Storage) })
            ArrowPreference(title = "下载管理",summary = downloadSummary,
                startAction = { SettingsLeadingIcon(AppSymbols.Download) },onClick = { open(Route.Downloads) })
            ArrowPreference(title = "通知隐藏管理",summary = "查看隐藏规则 / 恢复通知显示",
                startAction = { SettingsLeadingIcon(AppSymbols.Hide) },onClick = { open(Route.NotificationHiding) })
        } }
        sectionTitle("示例与关于")
        item { FormPreferences {
            ArrowPreference(title = "添加示例指令",summary = "体验指令与编辑；自动指令保持停用",
                startAction = { SettingsLeadingIcon(AppSymbols.Play) },
                onClick = { vm.work { vm.repo.installPreviewSamples(); vm.postNotice("已添加示例指令") } })
            BasicComponent(title = "应弦 Hukori",summary = "有所触动，自有响应。",
                startAction = { SettingsLeadingIcon(AppSymbols.Info) })
            BasicComponent(title = "版本",summary = BuildConfig.VERSION_NAME,
                startAction = { Spacer(Modifier.padding(end = 14.dp).size(28.dp)) })
        } }
    }
}
@Composable internal fun HookPage(vm: HukoriViewModel, back: () -> Unit, open: (Route) -> Unit) {
    val state by vm.state.collectAsState()
    val framework by vm.repo.framework.collectAsState()
    val service by vm.repo.frameworkConnection.collectAsState()
    val targets by vm.repo.frameworkTargets.targets.collectAsState()
    val reloadNotice by vm.repo.frameworkTargets.notice.collectAsState()
    val reloadSupported by vm.repo.frameworkTargets.supported.collectAsState()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current
    var reloadTarget by remember { mutableStateOf<HookedTarget?>(null) }
    var expandCounters by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(lifecycle, service) {
        lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                vm.repo.frameworkTargets.refresh()
                delay(2500)
            }
        }
    }
    val sortedCounters = remember(state.eventCounters) {
        state.eventCounters.entries.sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
    }
    val totalEventCount = remember(sortedCounters) { sortedCounters.sumOf { it.value } }
    val statusSummary = when {
        state.errors.isNotEmpty() -> "存在异常"
        state.connected && state.systemUiConnected -> "已就绪"
        state.connected -> "部分连接"
        else -> "未连接"
    }
    val statusAccent = when {
        state.errors.isNotEmpty() -> MiuixTheme.colorScheme.error
        state.connected -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    PageList("Hook 管理", back, overlay = {
        val target = reloadTarget
        ConfirmDialog(
            reloadTarget != null,
            "重载系统模块",
            "将更新所选进程中的应弦模块。运行任务或存储操作未结束时会保留当前实例，稍后可重试。",
            { reloadTarget = null },
        ) {
            target?.let { vm.repo.frameworkTargets.reload(it, true) }
            reloadTarget = null
        }
    }) {
        if (!state.connected) {
            sectionTitle("激活指引")
            item(key = "hook_activation_guide") {
                GroupCard {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("如何启用系统 Hook", style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.SemiBold)
                        MetaText("1. 打开 Xposed / LSPosed 管理器，进入模块列表。")
                        MetaText("2. 启用「应弦 Hukori」模块。")
                        MetaText("3. 勾选「系统框架 (android)」与「系统界面 (SystemUI)」作用域。")
                        MetaText("4. 正常重启设备后回到本页，确认下方通道均显示「已连接」。")
                    }
                }
            }
        }
        if (state.errors.isNotEmpty()) {
            sectionTitle("运行异常（${state.errors.size}）")
            item(key = "hook_errors") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.errorContainer),
                    insideMargin = PaddingValues(16.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                state.errors.entries.toList().forEachIndexed { index, (key, detail) ->
                                    if (index > 0) {
                                        HorizontalDivider(color = MiuixTheme.colorScheme.error.copy(alpha = 0.2f))
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.Top,
                                    ) {
                                        Icon(
                                            imageVector = AppSymbols.Info,
                                            contentDescription = null,
                                            modifier = Modifier.padding(top = 2.dp).size(20.dp),
                                            tint = MiuixTheme.colorScheme.error,
                                        )
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(
                                                text = key,
                                                style = MiuixTheme.textStyles.body2,
                                                fontWeight = FontWeight.SemiBold,
                                                color = MiuixTheme.colorScheme.onErrorContainer,
                                            )
                                            Text(
                                                text = detail,
                                                style = MiuixTheme.textStyles.footnote1,
                                                color = MiuixTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(
                                text = "复制诊断信息",
                                onClick = {
                                    val report = buildString {
                                        appendLine("应弦 Hukori ${BuildConfig.VERSION_NAME}")
                                        appendLine("框架：$framework / API ${state.api}")
                                        appendLine("连接：system=${state.connected}, systemui=${state.systemUiConnected}, shellProxy=${state.shellProxyConnected}, injectedShell=${state.injectedShellConnected}")
                                        appendLine("异常（${state.errors.size}）：")
                                        state.errors.forEach { (k, v) -> appendLine("- $k: $v") }
                                    }
                                    context.getSystemService(ClipboardManager::class.java)
                                        .setPrimaryClip(ClipData.newPlainText("Hook 诊断信息", report))
                                    vm.postNotice("已复制诊断信息")
                                },
                            )
                        }
                    }
                }
            }
        }

        sectionTitle("运行概况")
        item(key = "hook_overview") {
            GroupCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(AppSymbols.Layers, null, Modifier.size(20.dp), tint = statusAccent)
                        Text(
                            text = framework,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .padding(start = 8.dp)
                            .squircleSurface(statusAccent.copy(alpha = 0.14f), 10.dp)
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = statusSummary,
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.Medium,
                            color = statusAccent,
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    HookMetricTile("已注册 Hook", state.hooks.toString(), Modifier.weight(1f), highlight = state.hooks > 0)
                    HookMetricTile("执行中", state.running.size.toString(), Modifier.weight(1f), highlight = state.running.isNotEmpty())
                    HookMetricTile("跳过事件", state.dropped.toString(), Modifier.weight(1f), error = state.dropped > 0)
                }
            }
        }

        sectionTitle("模块更新")
        item(key = "hook_module_updates") {
            if (targets.isNotEmpty()) {
                FormPreferences {
                    targets.forEach { target ->
                        val critical = requiresSystemReloadConfirmation(target.processName)
                        val (label, tint) = when (target.state) {
                            HookedTarget.State.UP_TO_DATE -> "已是当前版本" to MiuixTheme.colorScheme.primary
                            HookedTarget.State.STALE -> "等待更新" to MiuixTheme.colorScheme.secondary
                            HookedTarget.State.RELOADING -> "正在重载" to MiuixTheme.colorScheme.primary
                            HookedTarget.State.FAILED -> "重载未完成" to MiuixTheme.colorScheme.error
                        }
                        val icon = when {
                            target.processName == "android" || target.processName.contains("system_server") -> AppSymbols.Layers
                            target.processName.contains("systemui") -> AppSymbols.AppRecording
                            else -> AppSymbols.Apps
                        }
                        BasicComponent(
                            title = target.processName,
                            summary = "已加载 v${target.loadedVersionCode} / $label",
                            startAction = { SettingsLeadingIcon(icon, tint) },
                            endActions = {
                                if (target.state == HookedTarget.State.RELOADING) {
                                    InfiniteProgressIndicator(size = 20.dp)
                                } else {
                                    TextButton(
                                        text = if (target.state == HookedTarget.State.UP_TO_DATE) "重新加载" else "重载",
                                        onClick = {
                                            if (critical) reloadTarget = target
                                            else vm.repo.frameworkTargets.reload(target)
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
            } else {
                FormPreferences {
                    BasicComponent(
                        title = if (reloadSupported) "暂无可重载进程" else "等待框架连接",
                        summary = if (reloadSupported) "当前未检测到已注入的模块进程" else "框架连接后可查看 API 102 进程状态并手动重载",
                        startAction = { SettingsLeadingIcon(AppSymbols.Refresh, MiuixTheme.colorScheme.onSurfaceVariantSummary) },
                    )
                }
            }
        }
        val updateMessages = listOfNotNull(
            reloadNotice.takeIf(String::isNotBlank),
            state.reloadReason.takeIf(String::isNotBlank),
        ).distinct()
        if (updateMessages.isNotEmpty()) {
            item(key = "hook_update_notice") { HintText(updateMessages.joinToString("\n")) }
        }
        item(key = "hook_update_hint") {
            HintText("应用更新后会尝试自动重载各进程；忙碌或交接未完成时保留旧版本，可在此手动重载。首次启用系统自动重载需要先正常重启一次。")
        }

        sectionTitle("连接通道")
        item(key = "hook_channels") {
            FormPreferences {
                ConnectionChannelRow("系统进程", "android / system_server", AppSymbols.Layers, state.connected, state.errors["bridge"])
                ConnectionChannelRow("系统界面", "com.android.systemui", AppSymbols.AppRecording, state.systemUiConnected)
                ConnectionChannelRow("应用 Shell 代理", "应用内 SU 通道", AppSymbols.Terminal, state.shellProxyConnected)
                ConnectionChannelRow("注入 Shell", "SystemUI SU 通道", AppSymbols.Processor, state.injectedShellConnected)
            }
        }

        if (sortedCounters.isNotEmpty()) {
            sectionTitle("事件计数（共 $totalEventCount 次）")
            item(key = "hook_event_counters") {
                val primaryCounters = sortedCounters.take(6)
                val extraCounters = sortedCounters.drop(6)
                GroupCard {
                    EventCounterGrid(primaryCounters)
                    if (extraCounters.isNotEmpty()) {
                        HukoriReveal(expandCounters, scene = HukoriDisclosureScene.FormSection) {
                            Column {
                                Spacer(Modifier.height(10.dp))
                                EventCounterGrid(extraCounters)
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 40.dp)
                                .clickable { expandCounters = !expandCounters },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = if (expandCounters) "收起其余计数" else "展开其余 ${extraCounters.size} 项",
                                style = MiuixTheme.textStyles.footnote1,
                                fontWeight = FontWeight.Medium,
                                color = MiuixTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        }

        sectionTitle("诊断与记录")
        item(key = "hook_diagnostics") {
            FormPreferences {
                ArrowPreference(
                    title = "运行记录",
                    summary = "查看指令与触发执行记录",
                    startAction = { SettingsLeadingIcon(AppSymbols.Log) },
                    onClick = { open(Route.Logs()) },
                )
            }
        }
    }
}

@Composable private fun HookMetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    highlight: Boolean = false,
    error: Boolean = false,
) {
    val containerColor = when {
        error -> MiuixTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
        highlight -> MiuixTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        else -> MiuixTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
    }
    val valueColor = when {
        error -> MiuixTheme.colorScheme.error
        highlight -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.onSurface
    }
    Column(
        modifier = modifier
            .squircleSurface(containerColor, 12.dp)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(value, style = MiuixTheme.textStyles.title3, fontWeight = FontWeight.SemiBold, color = valueColor)
        MetaText(label)
    }
}

@Composable private fun EventCounterGrid(entries: List<Map.Entry<String, Long>>) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        entries.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                pair.forEach { (name, count) ->
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .squircleSurface(MiuixTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f), 12.dp)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = count.toString(),
                            style = MiuixTheme.textStyles.title4,
                            fontWeight = FontWeight.SemiBold,
                            color = if (count > 0L) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = formatEventCounterLabel(name),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (pair.size == 1) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable private fun ConnectionChannelRow(title: String,summary: String,icon: ImageVector,ready: Boolean,error: String? = null) {
    val statusColor = when {
        error != null -> MiuixTheme.colorScheme.error
        ready -> MiuixTheme.colorScheme.primary
        else -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    }
    BasicComponent(
        title = title,
        summary = error ?: summary,
        startAction = { Icon(icon, null, Modifier.padding(end = 14.dp).size(28.dp), tint = statusColor) },
        endActions = {
            Box(
                modifier = Modifier
                    .squircleSurface(statusColor.copy(alpha = 0.12f), 8.dp)
                    .padding(horizontal = 8.dp, vertical = 3.dp),
            ) {
                Text(
                    text = when {
                        error != null -> "异常"
                        ready -> "已连接"
                        else -> "未连接"
                    },
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = if (ready || error != null) FontWeight.Medium else FontWeight.Normal,
                    color = statusColor,
                )
            }
        },
    )
}
@Composable internal fun WorkshopPage() {
    HukoriPage("创意工坊") { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = padding.calculateTopPadding(),
                    bottom = LocalFloatingBarInset.current,
                ),
            contentAlignment = Alignment.Center,
        ) {
            EmptyState(
                title = "指令，值得分享",
                summary = "云端指令库即将到来\n未来可从 GitHub 等来源发现并导入指令",
                icon = AppSymbols.CloudFill,
            )
        }
    }
}
@Composable internal fun EnginePage(vm: HukoriViewModel,back: ()->Unit) {
    val snapshot by vm.repo.snapshot.collectAsState()
    val value = snapshot.runtime
    var su by rememberSaveable(value.customSu) { mutableStateOf(value.customSu) }
    var saving by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val defaultSu = remember { RuntimePreferences().customSu }
    val hasUnsavedSu = su.trim() != value.customSu.trim()
    fun requestBack() {
        if (hasUnsavedSu) confirmDiscard = true else back()
    }
    TransientBackHandler(hasUnsavedSu) { confirmDiscard = true }
    fun update(transform: (RuntimePreferences) -> RuntimePreferences) {
        vm.work { vm.repo.updateRuntime(transform(vm.repo.snapshot.value.runtime)) }
    }
    PageList("脚本执行环境", ::requestBack, overlay = {
        ConfirmDialog(
            show = confirmDiscard,
            title = "放弃未保存的 SU 配置？",
            summary = "SU 启动命令已修改但尚未保存，离开页面将丢失此次更改。",
            dismiss = { confirmDiscard = false },
        ) {
            confirmDiscard = false
            back()
        }
    }) {
        sectionTitle("脚本引擎")
        item { FormPreferences {
            FormSwitchPreference(title = "JavaScript / MVEL",summary = "允许执行脚本与表达式",checked = value.scriptsEnabled,onCheckedChange = { enabled -> update { it.copy(scriptsEnabled = enabled) } })
            FormSwitchPreference(
                title = "JavaScript 执行加速",
                bottomAction = {
                    Text("复用内置环境提升速度，开启后限制内置对象与原型修改。默认关闭，保持完整兼容。",
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = MiuixTheme.textStyles.footnote1.fontSize * 0.9f),
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                },
                checked = value.jsAccelerationEnabled,
                onCheckedChange = { enabled -> update { it.copy(jsAccelerationEnabled = enabled) } },
                enabled = value.scriptsEnabled,
            )
            FormSwitchPreference(title = "Shell",summary = "允许执行 Shell 命令",checked = value.shellEnabled,onCheckedChange = { enabled -> update { it.copy(shellEnabled = enabled) } })
        } }
        sectionTitle("Shell 通道")
        item { FormPreferences {
            HukoriDropdownPreference(title = "执行通道",items = listOf("应用 SU 代理","注入 SU"),selectedIndex = if(value.shellChannel == ShellChannel.INJECTED) 1 else 0,
                onSelectedIndexChange = { index -> update { it.copy(shellChannel = if(index == 1) ShellChannel.INJECTED else ShellChannel.APP_PROXY) } },enabled = value.shellEnabled)
        } }
        item { HukoriContentSwap(value.shellChannel,Modifier.fillMaxWidth()) { channel ->
            HintText(if(channel == ShellChannel.INJECTED) "通过 SystemUI 中的 SU 会话执行" else "通过应弦应用中的 SU 会话执行")
        } }
        sectionTitle("SU 配置")
        item { FormBlocks {
            if (!value.shellEnabled) {
                HintText(if (hasUnsavedSu) "已关闭 Shell 开关，开启后可测试 SU 启动命令；已修改的命令仍可直接保存。" else "已关闭 Shell 开关，开启后可修改并测试 SU 启动命令。")
            }
            com.hewei.hukori.ui.design.HukoriLabelledInputLayout(label = "启动命令", modifier = Modifier.fillMaxWidth()) { geometry ->
                HukoriTextField(
                    value = su,
                    onValueChange = { su = it; testResult = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = "启动命令",
                    enabled = value.shellEnabled,
                    singleLine = true,
                    geometry = geometry,
                )
            }
            HintText("共享会话保留工作目录和环境变量；默认命令为 $defaultSu。")
            testResult?.let { (ok, detail) ->
                HintText(detail, error = !ok)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TextButton(
                    text = if (testing) "测试中…" else "测试命令",
                    onClick = {
                        val cmd = su.trim()
                        if (cmd.isBlank() || testing) return@TextButton
                        testing = true
                        testResult = null
                        vm.work {
                            val outcome = runCatching {
                                val parts = cmd.split(Regex("\\s+")).filter { it.isNotBlank() }
                                val proc = ProcessBuilder(parts + listOf("-c", "id")).redirectErrorStream(true).start()
                                val finished = proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
                                if (!finished) {
                                    proc.destroyForcibly()
                                    false to "测试超时（3 秒内未返回，请检查授权弹窗或命令参数）"
                                } else {
                                    val output = proc.inputStream.bufferedReader().use { it.readText() }.trim()
                                    if (proc.exitValue() == 0) true to "命令可用：${output.take(120).ifBlank { "返回码 0" }}"
                                    else false to "退出码 ${proc.exitValue()}：${output.take(120).ifBlank { "无输出" }}"
                                }
                            }.getOrElse { false to "测试失败：${it.message ?: "无法启动进程"}" }
                            withContext(Dispatchers.Main) {
                                testResult = outcome
                                testing = false
                            }
                        }
                    },
                    enabled = value.shellEnabled && !testing && su.isNotBlank(),
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = "恢复默认",
                    onClick = { su = defaultSu; testResult = null },
                    enabled = value.shellEnabled && su.trim() != defaultSu,
                    modifier = Modifier.weight(1f),
                )
            }
            Button(onClick = { saving = true; vm.work {
                try { vm.repo.updateRuntime(vm.repo.snapshot.value.runtime.copy(customSu = su.trim())); vm.postNotice("SU 配置已保存") }
                finally { withContext(Dispatchers.Main) { saving = false } }
            } },enabled = !saving && su.isNotBlank() && hasUnsavedSu,modifier = Modifier.fillMaxWidth(),colors = ButtonDefaults.buttonColorsPrimary()) {
                Text("保存 SU 配置", color = MiuixTheme.colorScheme.onPrimary)
            }
        } }
    }
}
@Composable internal fun VariablesPage(vm:HukoriViewModel,back:()->Unit) = VariableManagerPage(vm,null,back)
@Composable internal fun VariableDialog(original: String,initial: VariableValue,dismiss: ()->Unit,show: Boolean = true,onFinished: (() -> Unit)? = null,save: suspend (String,VariableValue)->Unit) {
    var name by rememberSaveable(original) { mutableStateOf(original) }
    var value by rememberSaveable(original) { mutableStateOf(if(initial.type==VariableType.DICTIONARY) initial.dictionary?.let{runCatching{DictionaryValues.json(it).toString()}.getOrDefault("{}")} ?: "{}" else if(initial.items!=null) Wire.json.encodeToString(kotlinx.serialization.json.JsonArray.serializer(),kotlinx.serialization.json.JsonArray(initial.items.orEmpty().map { when(initial.type){VariableType.STRING->kotlinx.serialization.json.JsonPrimitive(it);VariableType.INT64->kotlinx.serialization.json.JsonPrimitive(it.toLong());else->kotlinx.serialization.json.JsonPrimitive(it.toBooleanStrict())} })) else initial.scalar) }
    var kind by rememberSaveable(original) { mutableStateOf(VariableKind.of(initial)) }
    var assigned by rememberSaveable(original) { mutableStateOf(initial.isSet) }
    var secret by rememberSaveable(original) { mutableStateOf(initial.secret) }
    var error by remember { mutableStateOf("") }
    val scope=rememberCoroutineScope()
    var saving by remember{mutableStateOf(false)}
    val action = rememberPopupAction(show)
    val currentAction by rememberUpdatedState(action)
    val active by rememberUpdatedState(show && LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun acceptsInput() = alive && active && currentAction === action
    fun cancel() { if (acceptsInput() && !saving) action.execute(dismiss) }
    FormDialog(scrollHeader=true, show=show,title=if(original.isBlank())"新增变量" else "编辑变量",onDismissRequest=::cancel,onDismissFinished={onFinished?.invoke()}) {
        FormDialogBody(actions={Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            HukoriDialogButton("取消",::cancel,Modifier.weight(1f),enabled=!saving)
            HukoriDialogButton("保存",onClick={if(!acceptsInput() || saving)return@HukoriDialogButton;action.execute { saving=true;scope.launch {try {
                if(!acceptsInput())return@launch
                VariableValues.name(name)
                val next=if(kind==VariableKind.OBJECT)kind.empty()else if(!assigned)kind.empty()else {
                    val content:Any?=if(kind==VariableKind.DICTIONARY)DictionaryValues.fromJson(value)else if(kind.list)CapabilityRules.plain(Wire.json.parseToJsonElement(value))else when(kind.element){VariableType.INT64->value.trim().toLong();VariableType.BOOLEAN->value.equals("true", ignoreCase = true);else->value}
                    VariableValues.encode(kind,content)
                }
                error="";save(name,next.copy(secret = secret));if(acceptsInput())dismiss()
            }catch(e:CancellationException){throw e}catch(e:Exception){if(acceptsInput()){error=e.message ?: "保存失败";action.finish()}}finally{saving=false}}}},modifier=Modifier.weight(1f),enabled=!saving && !action.pending,primary=true)
        }}) {
            EditorField("名称",name){name=it}
            CapabilityChoice("类型",kind.name,VariableKind.entries.map{it.name},{variableKindDisplayName(VariableKind.valueOf(it))}){
                kind=VariableKind.valueOf(it)
                when {
                    kind == VariableKind.DICTIONARY && value.isBlank() -> value = "{}"
                    kind.list && value.isBlank() -> value = "[]"
                    !kind.list && kind.element == VariableType.BOOLEAN -> value = value.equals("true", ignoreCase = true).toString()
                    !kind.list && kind.element == VariableType.INT64 && value.toLongOrNull() == null -> value = "0"
                }
            }
            InlineHelpText(kind==VariableKind.OBJECT, "对象实例由脚本或动作写入；这里保存对象声明。进程重启后需重新创建。")
            HukoriReveal(kind!=VariableKind.OBJECT, scene = HukoriDisclosureScene.FormSection) { FormBlocks {
                FormSwitchPreference(title="已赋值",checked=assigned,onCheckedChange={assigned=it})
                HukoriReveal(assigned, scene = HukoriDisclosureScene.DependentField) {
                    when {
                        !kind.list && kind.element == VariableType.BOOLEAN -> {
                            val checked = value.equals("true", ignoreCase = true)
                            FormSwitchPreference(
                                title = "布尔值",
                                summary = if (checked) "当前为真（true）" else "当前为假（false）",
                                checked = checked,
                                onCheckedChange = { value = it.toString() },
                            )
                        }
                        !kind.list && kind.element == VariableType.INT64 -> {
                            com.hewei.hukori.ui.design.HukoriLabelledInputLayout(label = "整数值", modifier = Modifier.fillMaxWidth()) { geometry ->
                                HukoriTextField(
                                    value = value,
                                    onValueChange = { value = it },
                                    modifier = Modifier.fillMaxWidth(),
                                    label = "整数值",
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    geometry = geometry,
                                )
                            }
                        }
                        else -> EditorField(if(kind==VariableKind.DICTIONARY)"字典内容（JSON 对象）" else if(kind.list)"内容（JSON 列表，例如 [1, 2]）" else "内容",value,multiline=true){value=it}
                    }
                }
                FormSwitchPreference(
                    title = "敏感内容（隐藏显示）",
                    summary = "在列表和搜索中隐藏真实值",
                    checked = secret,
                    onCheckedChange = { secret = it },
                )
            } }
            HukoriReveal(error.isNotBlank(), scene = HukoriDisclosureScene.ValidationMessage){HintText(error,true)}
        }
    }
}

private enum class LogStatusFilter(val label: String) {
    ALL("全部"),
    FAILED("失败与超时"),
    RUNNING("运行中"),
    COMPLETED("已完成"),
}

@Composable internal fun LogPage(
    vm: HukoriViewModel,
    id: String,
    back: () -> Unit,
    actionsOnly: Boolean = false,
    openEditor: ((Route.Editor) -> Unit)? = null,
    openResult: (String) -> Unit,
) {
    val records by vm.records.collectAsState()
    val clearedIds by vm.clearedRecordIds.collectAsState()
    val clearedCutoffs by vm.clearedLogCutoffs.collectAsState()
    val formatter = remember { SimpleDateFormat("MM-dd HH:mm:ss",Locale.getDefault()) }
    var query by rememberSaveable(id) { mutableStateOf("") }
    var statusFilter by rememberSaveable(id) { mutableStateOf(LogStatusFilter.ALL.name) }
    var confirmClear by remember { mutableStateOf(false) }
    var ruleDetail by remember(id) { mutableStateOf<RuleDefinition?>(null) }
    LaunchedEffect(id) {
        if (id.isBlank()) { ruleDetail = null; return@LaunchedEffect }
        ruleDetail = withContext(Dispatchers.IO) { runCatching { vm.repo.getRule(id) }.getOrNull() }
    }
    val selectedFilter = remember(statusFilter) { runCatching { LogStatusFilter.valueOf(statusFilter) }.getOrDefault(LogStatusFilter.ALL) }
    val scopedRecords = remember(records, clearedIds, clearedCutoffs, id) {
        val globalCutoff = clearedCutoffs[""] ?: 0L
        records.filter { rec ->
            val scopeMatches = id.isBlank() || rec.ruleId == id
            val cutoff = maxOf(globalCutoff, clearedCutoffs[rec.ruleId] ?: 0L)
            scopeMatches && rec.id !in clearedIds && (rec.status == RunStatus.RUNNING || rec.startedAt > cutoff)
        }
    }
    val ruleTitle = remember(id, ruleDetail, scopedRecords, actionsOnly) {
        if (id.isBlank()) {
            if (actionsOnly) "动作记录" else "运行记录"
        } else {
            val name = ruleDetail?.name?.ifBlank { null } ?: scopedRecords.firstOrNull()?.ruleName?.ifBlank { null }
            if (name != null) "$name / 记录" else if (actionsOnly) "动作记录" else "运行记录"
        }
    }
    val hasClearable = remember(scopedRecords) { scopedRecords.any { it.status != RunStatus.RUNNING } }

    OverlaySearchList(
        title = ruleTitle,
        query = query,
        onQueryChange = { query = it },
        searchLabel = "搜索指令名、错误或触发事件",
        back = back,
        actions = {
            if (id.isNotBlank() && openEditor != null) {
                TopBarIconButton(
                    onClick = { openEditor(Route.Editor(id, ruleDetail?.isCommand == true)) },
                    icon = AppSymbols.Edit,
                    contentDescription = "编辑指令",
                )
            }
            if (hasClearable) {
                TopBarIconButton(
                    onClick = { confirmClear = true },
                    icon = AppSymbols.Delete,
                    contentDescription = "清空历史",
                )
            }
        },
        overlay = {
            ConfirmDialog(
                show = confirmClear,
                title = "清空历史记录",
                summary = "将清除当前列表中已结束的运行记录（正在执行的任务会保留）。",
                dismiss = { confirmClear = false },
            ) {
                val clearable = scopedRecords.filter { it.status != RunStatus.RUNNING }
                val idsToClear = clearable.map { it.id }.toSet()
                val cutoff = maxOf(System.currentTimeMillis(), clearable.maxOfOrNull { it.startedAt } ?: 0L)
                vm.clearLogsBefore(id, cutoff, idsToClear)
                confirmClear = false
                vm.postNotice("已清空 ${idsToClear.size} 条历史记录")
            }
        },
    ) { searching ->
        item(key = "log_status_filters") {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                LogStatusFilter.entries.forEach { option ->
                    val chosen = option == selectedFilter
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(if (chosen) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.surfaceContainer)
                            .clickable { statusFilter = option.name }
                            .padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = option.label,
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (chosen) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
        val activeQuery = if (searching) query.trim() else ""
        val filtered = scopedRecords.filter { record ->
            val matchesStatus = when (selectedFilter) {
                LogStatusFilter.ALL -> true
                LogStatusFilter.FAILED -> record.status == RunStatus.FAILED || record.status == RunStatus.TIMED_OUT || record.status == RunStatus.UNAVAILABLE
                LogStatusFilter.RUNNING -> record.status == RunStatus.RUNNING
                LogStatusFilter.COMPLETED -> record.status == RunStatus.SUCCESS || record.status == RunStatus.NOT_MATCHED || record.status == RunStatus.SKIPPED || record.status == RunStatus.CANCELLED
            }
            val matchesQuery = activeQuery.isBlank() ||
                record.ruleName.contains(activeQuery, ignoreCase = true) ||
                record.error.orEmpty().contains(activeQuery, ignoreCase = true) ||
                record.triggerEvent?.let { formatTriggerEventSummary(it) }.orEmpty().contains(activeQuery, ignoreCase = true)
            matchesStatus && matchesQuery
        }
        if (filtered.isEmpty()) {
            item {
                if (activeQuery.isNotBlank() || selectedFilter != LogStatusFilter.ALL) {
                    EmptyState("没有匹配的运行记录", "尝试切换筛选状态或更改搜索关键词", AppSymbols.Search)
                } else {
                    EmptyState("等待一次触动", "真实执行后在这里查看结果", AppSymbols.RecentTasks)
                }
            }
        }
        items(filtered, key = { it.id }) { record ->
            val statusColor = when (record.status) {
                RunStatus.FAILED, RunStatus.TIMED_OUT -> MiuixTheme.colorScheme.error
                RunStatus.SUCCESS, RunStatus.RUNNING -> MiuixTheme.colorScheme.primary
                RunStatus.NOT_MATCHED, RunStatus.SKIPPED, RunStatus.CANCELLED, RunStatus.UNAVAILABLE -> MiuixTheme.colorScheme.onSurfaceVariantSummary
            }
            Card(
                modifier = Modifier.fillMaxWidth().animateItem(),
                insideMargin = PaddingValues(14.dp),
                pressFeedbackType = PressFeedbackType.Sink,
                showIndication = true,
                onClick = { openResult(record.id) },
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(record.ruleName, style = MiuixTheme.textStyles.headline2, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        MetaText("${formatter.format(Date(record.startedAt))} / ${formatExecutionDuration(record.runtimeDurationNs)}")
                        record.triggerEvent?.let { event ->
                            MetaText("触发：${formatTriggerEventSummary(event)}")
                        }
                    }
                    Box(
                        modifier = Modifier
                            .squircleSurface(statusColor.copy(alpha = 0.12f), 8.dp)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(
                            text = record.status.displayName(),
                            style = MiuixTheme.textStyles.footnote1,
                            fontWeight = FontWeight.Medium,
                            color = statusColor,
                        )
                    }
                    Icon(AppSymbols.ChevronForward, null, Modifier.padding(start = 8.dp).size(18.dp))
                }
                record.error?.let { MetaText(it, true, Modifier.padding(top = 8.dp)) }
                if (record.status == RunStatus.RUNNING) TextButton("取消执行", { vm.cancel(record) }, Modifier.padding(top = 8.dp))
            }
        }
    }
}

private val builtinTriggerTitles: Map<String, String> by lazy {
    BuiltinCapabilities.definitions
        .mapNotNull { def -> def.trigger?.provider?.takeIf { it.isNotBlank() }?.let { it to def.name } }
        .toMap()
}

internal fun formatEventCounterLabel(rawKey: String): String {
    builtinTriggerTitles[rawKey]?.let { return it }
    val normalized = rawKey.lowercase()
    return when {
        normalized.contains("hook") -> "方法 Hook"
        normalized.contains("broadcast") -> "系统广播"
        normalized.contains("setting") -> "系统设置变更"
        normalized.contains("notification") -> "通知事件"
        normalized.contains("screen") -> "屏幕状态"
        normalized.contains("key") -> "按键事件"
        normalized.contains("app") || normalized.contains("package") || normalized.contains("activity") -> "应用 / 窗口事件"
        normalized.contains("time") || normalized.contains("alarm") || normalized.contains("schedule") -> "定时触发"
        normalized.contains("wifi") || normalized.contains("wlan") -> "Wi-Fi 状态"
        normalized.contains("bluetooth") -> "蓝牙状态"
        normalized.contains("battery") || normalized.contains("charge") -> "电池 / 充电"
        normalized.contains("network") || normalized.contains("vpn") -> "网络状态"
        normalized.contains("gesture") || normalized.contains("touch") -> "手势 / 触摸"
        normalized.contains("nfc") -> "NFC 标签"
        normalized.contains("clipboard") -> "剪贴板变化"
        normalized.contains("audio") || normalized.contains("volume") -> "音频 / 音量"
        normalized.contains("telephony") || normalized.contains("call") || normalized.contains("sms") -> "通话 / 短信"
        normalized.contains("file") || normalized.contains("media") -> "文件 / 媒体"
        normalized.contains("variable") -> "变量变更"
        normalized.contains("auth") || normalized.contains("credential") -> "锁屏验证"
        else -> rawKey
    }
}

internal fun formatTriggerEventSummary(event: TriggerEvent): String {
    val label = builtinTriggerTitles[event.provider] ?: formatEventCounterLabel(event.provider)
    val detail = event.values.entries.firstOrNull { (_, v) ->
        val s = v.toString().trim('"')
        s.isNotBlank() && s != "null"
    }?.let { (_, v) -> v.toString().trim('"').take(36) }
    return if (detail != null) "$label / $detail" else label
}
