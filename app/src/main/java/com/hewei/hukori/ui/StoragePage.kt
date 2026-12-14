package com.hewei.hukori.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.GestureImportResources
import com.hewei.hukori.data.ShareActions
import com.hewei.hukori.data.StoreConnectionState
import com.hewei.hukori.data.loadGesturePreview
import com.hewei.hukori.model.CommandTransfer
import com.hewei.hukori.model.GesturePackage
import com.hewei.hukori.model.ImportPreview
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable internal fun StoragePage(vm:HukoriViewModel,back:()->Unit) {
    val state by vm.repo.connection.collectAsState()
    val message by vm.repo.message.collectAsState()
    val generation by vm.repo.generation.collectAsState()
    val index by vm.repo.readIndex.collectAsState()
    val engine by vm.repo.storageEngine.collectAsState()
    val collections by vm.repo.collections.collectAsState()
    val lastBackupInfo by vm.lastBackupInfo.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hybrid = engine == "hybrid-sqlite-lmdb"
    val formatter = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }

    var ruleCount by remember { mutableIntStateOf(0) }
    var legacyBackupCount by remember { mutableStateOf<Int?>(null) }
    var advancedOpen by rememberSaveable { mutableStateOf(false) }
    val advancedDisclosure = rememberHukoriDisclosureState(advancedOpen, HukoriDisclosureScene.FormSection)

    LaunchedEffect(state) {
        while (state == StoreConnectionState.CONNECTED) {
            withContext(Dispatchers.IO) { runCatching { vm.repo.refreshStorageStatus() } }
            kotlinx.coroutines.delay(1500)
        }
    }
    LaunchedEffect(state, generation) {
        if (state == StoreConnectionState.CONNECTED) {
            withContext(Dispatchers.IO) {
                ruleCount = runCatching { vm.repo.allCards().size }.getOrDefault(0)
                legacyBackupCount = runCatching { vm.repo.legacyMigrationPreview()?.rules?.size }.getOrNull()
                val fetchedBackup = runCatching { vm.repo.systemBackupInfo() }.getOrNull()
                withContext(Dispatchers.Main) { vm.lastBackupInfo.value = fetchedBackup }
            }
        }
    }

    var confirm by remember { mutableStateOf("") }
    var pendingConfirm by remember { mutableStateOf("") }
    var preview by remember { mutableStateOf<com.hewei.hukori.model.RuleSnapshot?>(null) }
    var importing by remember { mutableStateOf(false) }
    var importPreview by remember { mutableStateOf<ImportPreview?>(null) }
    var importError by remember { mutableStateOf("") }
    val importResources = remember(importPreview) { GestureImportResources(importPreview) }
    DisposableEffect(importResources) { onDispose { importResources.close() } }
    var importAlive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { importAlive = false } }
    val pickImportFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null || importing || !importAlive) return@rememberLauncherForActivityResult
        importing = true
        importError = ""
        scope.launch {
            try {
                val loaded = loadGesturePreview { ShareActions.readPreview(context, uri) }
                if (importAlive) importPreview = loaded else GesturePackage.discard(loaded)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (importAlive) importError = failure.message ?: "无法读取备份文件"
            } finally {
                if (importAlive) importing = false
            }
        }
    }

    PageList("系统存储", back) {
        item(key = "storage_status") {
            GroupCard {
                Text(
                    when (state) {
                        StoreConnectionState.CONNECTED -> "系统存储已连接"
                        StoreConnectionState.SELECTION_REQUIRED -> "请选择存储引擎"
                        StoreConnectionState.INCOMPATIBLE -> "请更新系统后端"
                        StoreConnectionState.READ_ONLY_RECOVERY -> "恢复副本：只读"
                        else -> "离线缓存：只读"
                    },
                    style = MiuixTheme.textStyles.headline2,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(6.dp))
                MetaText("当前共保存 $ruleCount 条指令 / ${collections.size} 个集合（版本 $generation）")
                val backupStatus = buildString {
                    val info = lastBackupInfo
                    if (info != null) {
                        append("最近系统备份：${formatter.format(Date(info.timestampMs))}（${info.ruleCount} 条指令 / ${info.collectionCount} 个集合）")
                    } else {
                        append("尚未记录到系统备份")
                    }
                    legacyBackupCount?.let { count ->
                        append(" / 检测到旧配置备份（$count 条规则）")
                    }
                }
                MetaText(backupStatus, modifier = Modifier.padding(top = 4.dp))
                if (message.isNotEmpty()) MetaText(message, modifier = Modifier.padding(top = 4.dp))
            }
        }

        sectionTitle("备份与迁移")
        item(key = "storage_backup_actions") {
            FormPreferences {
                BasicComponent(
                    title = "创建系统备份",
                    summary = "在系统存储中生成一份校验过的快照副本",
                    startAction = { Icon(AppSymbols.Backup, null, Modifier.padding(end = 14.dp).size(26.dp), tint = MiuixTheme.colorScheme.primary) },
                    onClick = {
                        vm.work {
                            val info = vm.repo.backup()
                            withContext(Dispatchers.Main) { vm.lastBackupInfo.value = info }
                            vm.postNotice("系统备份已完成")
                        }
                    },
                )
                BasicComponent(
                    title = "从系统备份恢复",
                    summary = "保留当前库副本，恢复最近一次校验通过的系统备份",
                    startAction = { Icon(AppSymbols.Reset, null, Modifier.padding(end = 14.dp).size(26.dp), tint = MiuixTheme.colorScheme.onSurface) },
                    onClick = { confirm = "restore" },
                )
                BasicComponent(
                    title = "导出便携备份文件",
                    summary = "将全部指令、集合与关联组件导出为可分享文件",
                    startAction = { Icon(AppSymbols.Share, null, Modifier.padding(end = 14.dp).size(26.dp), tint = MiuixTheme.colorScheme.onSurface) },
                    onClick = {
                        vm.work {
                            val rules = vm.repo.allCards().map { vm.repo.getRule(it.id) }
                            val groups = vm.repo.collections.value
                            if (rules.isEmpty() && groups.isEmpty()) {
                                vm.postNotice("当前没有可导出的指令或集合")
                            } else {
                                if (ShareActions.share(context, rules, groups, vm.repo.componentDependencies(rules))) {
                                    vm.postNotice("已生成包含 ${rules.size} 条指令的导出文件")
                                }
                            }
                        }
                    },
                )
                BasicComponent(
                    title = if (importing) "正在导入文件…" else "从便携文件导入",
                    summary = "导入导出的 JSON / 文本备份，自动指令默认保持停用",
                    startAction = { Icon(AppSymbols.Import, null, Modifier.padding(end = 14.dp).size(26.dp), tint = MiuixTheme.colorScheme.onSurface) },
                    enabled = !importing && state == StoreConnectionState.CONNECTED,
                    onClick = { pickImportFile.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                )
                BasicComponent(
                    title = "查看旧配置备份",
                    summary = if (legacyBackupCount != null) "检测到 $legacyBackupCount 条旧配置规则，可选择合并或导出" else "检查是否存在可迁移的历史旧配置",
                    startAction = { Icon(AppSymbols.Recent, null, Modifier.padding(end = 14.dp).size(26.dp), tint = MiuixTheme.colorScheme.onSurface) },
                    onClick = {
                        vm.work {
                            val loaded = vm.repo.legacyMigrationPreview()
                            if (loaded == null) vm.postNotice("没有检测到旧配置备份")
                            else withContext(Dispatchers.Main) { preview = loaded }
                        }
                    },
                )
            }
        }

        item(key = "storage_advanced_maintenance") {
            Column(Modifier.fillMaxWidth()) {
                DisclosureHeading(
                    title = "高级维护",
                    state = advancedDisclosure,
                    onToggle = { advancedOpen = !advancedOpen },
                )
                HukoriReveal(advancedDisclosure) {
                    FormBlocks {
                        GroupCard {
                            Text("索引与存储机制", style = MiuixTheme.textStyles.body1, fontWeight = FontWeight.Medium)
                            Spacer(Modifier.height(4.dp))
                            if (hybrid) {
                                MetaText("保存由事务库确认，列表和搜索自动使用读取索引。")
                                MetaText(
                                    when (index.state) {
                                        "ready" -> "读取索引已同步"
                                        "warming", "rebuilding" -> "读取索引准备中，数据可正常读写"
                                        "catching_up" -> "索引待同步 ${index.pendingRules} 条变更；当前为最新已保存数据"
                                        "fallback" -> "读取索引暂不可用，已切回事务库"
                                        else -> if (engine.isBlank()) "等待系统存储连接" else "读取索引状态待刷新"
                                    },
                                    modifier = Modifier.padding(top = 4.dp),
                                )
                            } else {
                                MetaText(if (engine.isBlank()) "等待系统存储连接" else "规则、设置与搜索同步保存，保存完成即可读取最新数据。")
                            }
                        }
                        if (hybrid) {
                            FormPreferences {
                                BasicComponent(
                                    title = "重建读取索引",
                                    summary = "不修改已保存的规则和设置，仅重新同步检索索引",
                                    startAction = { Icon(AppSymbols.Refresh, null, Modifier.padding(end = 14.dp).size(24.dp), tint = MiuixTheme.colorScheme.onSurface) },
                                    onClick = {
                                        vm.work {
                                            vm.repo.rebuildReadIndex()
                                            vm.postNotice("已提交索引重建")
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        sectionTitle("危险操作")
        item(key = "storage_danger_zone") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.errorContainer.copy(alpha = 0.5f)),
            ) {
                BasicComponent(
                    title = "删除应弦系统数据",
                    summary = "永久清除全部规则、设置、历史、草稿、备份及密钥，无法撤销",
                    startAction = { Icon(AppSymbols.Delete, null, Modifier.padding(end = 14.dp).size(26.dp), tint = MiuixTheme.colorScheme.error) },
                    titleColor = BasicComponentDefaults.titleColor(color = MiuixTheme.colorScheme.error),
                    onClick = { confirm = "clear" },
                )
            }
        }
        item(key = "storage_footer_hint") {
            HintText("清除应用本体存储或卸载应用会保留系统存储。重新安装并恢复连接后可继续读取。")
        }
    }

    RetainedPopup(confirm.takeIf { it.isNotEmpty() }) { request, show, finished ->
        val action = rememberPopupAction(show)
        val destructive = request == "clear" || request == "replace"
        FormDialog(
            show = show,
            title = when (request) {
                "clear" -> "删除全部系统数据"
                "restore" -> "从系统备份恢复"
                "replace" -> "替换为旧规则库"
                else -> "确认操作"
            },
            summary = when (request) {
                "clear" -> "此操作将永久删除当前用户的全部应弦规则、设置、历史、备份和密钥，且不可恢复。"
                "restore" -> "最近系统备份将成为权威数据，当前库会保留在系统目录中供排查。"
                else -> "用旧配置中的规则、变量和执行设置替换系统端对应数据。其他设置保留。"
            },
            onDismissRequest = { action.execute { confirm = "" } },
            onDismissFinished = { action.finish(); finished() },
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HukoriDialogButton("取消", { action.execute { confirm = "" } }, Modifier.weight(1f))
                HukoriDialogButton(
                    text = when (request) {
                        "clear" -> "永久删除"
                        "replace" -> "确认替换"
                        else -> "确认恢复"
                    },
                    onClick = {
                        if (action.execute {
                                vm.work {
                                    when (request) {
                                        "clear" -> {
                                            vm.repo.clearSystemData()
                                            withContext(Dispatchers.Main) { vm.lastBackupInfo.value = null }
                                            vm.postNotice("已删除应弦系统数据")
                                        }
                                        "restore" -> {
                                            vm.repo.restoreBackup()
                                            vm.postNotice("已从系统备份恢复")
                                        }
                                        "replace" -> {
                                            vm.repo.applyLegacyMigration(true)
                                            vm.postNotice("已替换为旧配置规则库")
                                        }
                                    }
                                }
                            }) confirm = ""
                    },
                    modifier = Modifier.weight(1f),
                    primary = !destructive,
                    destructive = destructive,
                )
            }
        }
    }

    RetainedPopup(preview) { old, show, finished ->
        FormDialog(
            scrollHeader = true,
            show = show,
            title = "旧数据预览",
            onDismissRequest = { preview = null },
            onDismissFinished = {
                finished()
                if (pendingConfirm.isNotEmpty()) {
                    confirm = pendingConfirm
                    pendingConfirm = ""
                }
            },
        ) {
            FormDialogBody(actions = { HukoriDialogButton("关闭", { preview = null }, Modifier.fillMaxWidth()) }) {
                Text("${old.rules.size} 条规则 / ${old.globals.size} 个全局变量", fontWeight = FontWeight.Medium)
                old.rules.take(10).forEach { Text(it.name, style = MiuixTheme.textStyles.body2) }
                if (old.rules.size > 10) MetaText("…其余 ${old.rules.size - 10} 条规则")
                HintText("合并时保留系统端同 ID 规则，仅添加不同 ID。替换会覆盖规则、变量和执行设置。")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton("合并新增", {
                        preview = null
                        vm.work {
                            vm.repo.applyLegacyMigration(false)
                            vm.postNotice("已合并旧配置中的新增规则")
                        }
                    }, Modifier.weight(1f), colors = ButtonDefaults.textButtonColorsPrimary())
                    TextButton("导出旧规则", {
                        vm.work {
                            if (ShareActions.share(vm.getApplication(), old.rules)) {
                                vm.postNotice("已导出旧配置规则")
                            }
                        }
                    }, Modifier.weight(1f))
                }
                TextButton("替换规则库…", {
                    pendingConfirm = "replace"
                    preview = null
                }, Modifier.fillMaxWidth())
            }
        }
    }

    val importDialogShown = importing || importPreview != null || importError.isNotEmpty()
    val importAction = rememberPopupAction(importDialogShown)
    FormOverlayDialog(
        scrollHeader = true,
        show = importDialogShown,
        title = "导入便携备份",
        onDismissRequest = { if (!importing) importAction.execute { importPreview = null; importError = "" } },
        onDismissFinished = importAction::finish,
    ) {
        val (reading, shownPreview, shownError) = rememberPopupSnapshot(
            importDialogShown,
            Triple(importing, importPreview, importError),
        )
        FormDialogBody(actions = {
            shownPreview?.let { ready ->
                HukoriDialogButton(
                    text = "导入",
                    onClick = {
                        if (importAlive && importPreview === ready && !importing) importAction.execute {
                            val lease = importResources.acquire()
                            importing = true
                            vm.work {
                                try {
                                    val materialized = CommandTransfer.materialize(ready)
                                    vm.repo.importRules(
                                        materialized.rules,
                                        materialized.collections,
                                        materialized.components,
                                        materialized.contextMenus,
                                        images = materialized.images,
                                        gestures = materialized.gestures,
                                    )
                                    withContext(Dispatchers.Main) {
                                        if (importAlive && importPreview === ready) {
                                            importPreview = null
                                            importError = ""
                                        }
                                    }
                                    vm.postNotice("已从文件导入 ${materialized.rules.size} 条指令")
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (failure: Exception) {
                                    withContext(Dispatchers.Main) {
                                        if (importAlive && importPreview === ready) {
                                            importError = failure.message ?: "导入失败，请重试"
                                            importAction.finish()
                                        }
                                    }
                                } finally {
                                    lease.close()
                                    withContext(NonCancellable + Dispatchers.Main) {
                                        if (importAlive) importing = false
                                    }
                                }
                            }.invokeOnCompletion { lease.close() }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = ready.canImport && !importAction.pending && !importing,
                    primary = true,
                )
            }
            if (!reading) {
                HukoriDialogButton(
                    text = "关闭",
                    onClick = { importAction.execute { importPreview = null; importError = "" } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }) {
            if (reading) LoadingPlaceholder()
            if (shownError.isNotEmpty()) HintText(shownError, true)
            shownPreview?.let { ready ->
                Text("${ready.title} / ${ready.rules.size} 条指令", fontWeight = FontWeight.Medium)
                ready.rules.take(10).forEach { Text(it.name, style = MiuixTheme.textStyles.body2) }
                if (ready.rules.size > 10) MetaText("…其余 ${ready.rules.size - 10} 条指令")
                ready.issues.forEach { HintText(it, true) }
                HukoriReveal(ready.gestures.isNotEmpty(), scene = HukoriDisclosureScene.DependentField) {
                    HintText("携带 ${ready.gestures.size} 个手势；同 ID 同内容复用，冲突内容保留为新 ID，并重映射静态引用。")
                }
                HukoriReveal(ready.dynamicGestures.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) {
                    HintText("动态手势依赖需核对，表达式不会被执行或改写：\n" + ready.dynamicGestures.joinToString("\n"), true)
                }
                if (ready.canImport) HintText("导入后自动指令保持停用；所有内容保存为新副本。")
            }
        }
    }
}
