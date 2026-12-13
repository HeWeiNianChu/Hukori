package com.hewei.hukori.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.hewei.hukori.data.CommandClipboard
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassScrollableTabRow
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRowDefaults
import top.yukonga.miuix.kmp.glass.GlassTabRowDefaults
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable internal fun CommandClipboardPage(vm: HukoriViewModel, route: Route.Clipboard, back: ()->Unit) {
    val all by CommandClipboard.entries.collectAsState()
    var filter by rememberSaveable { mutableStateOf(route.kind) }
    var preview by remember { mutableStateOf<ClipboardEntry?>(null) }
    var pasting by remember { mutableStateOf(false) }
    var pendingDeleteIds by remember { mutableStateOf(emptySet<String>()) }
    var confirmClear by remember { mutableStateOf(false) }
    val undo = LocalHukoriUndo.current
    val entries=all.filter { it.id !in pendingDeleteIds && (filter==null || it.fragment.kind==filter) }
    PageList(
        title = if(route.target==null)"全局剪贴板" else "粘贴${route.target.kind.editorLabel()}",
        back = back,
        actions = {
            if (entries.isNotEmpty()) {
                TopBarIconButton(
                    onClick = { confirmClear = true },
                    icon = AppSymbols.Clear,
                    contentDescription = "清空剪贴板",
                    enabled = !pasting,
                    modifier = Modifier.testTag("clipboard_clear"),
                )
            }
        },
        overlay = {
            FormOverlayDialog(
                show = confirmClear,
                title = "清空剪贴板？",
                summary = "将清空当前列表中的 ${entries.size} 条复制记录。",
                onDismissRequest = { confirmClear = false },
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    HukoriDialogButton("取消", { confirmClear = false }, Modifier.weight(1f))
                    HukoriDialogButton(
                        "清空",
                        {
                            val targets = entries.map { it.id }
                            confirmClear = false
                            targets.forEach(CommandClipboard::remove)
                            vm.notice.value = "已清空 ${targets.size} 条复制记录"
                        },
                        Modifier.weight(1f),
                        destructive = true,
                    )
                }
            }
        },
    ) {
        item { HintText("复制内容仅保留在本次应用会话中，应用进程结束后清空。") }
        if(route.target==null)item {
            val kinds = listOf<CapabilityKind?>(null) + CapabilityKind.entries
            ClipboardFilterTabs(kinds.map { it?.editorLabel() ?: "全部" },
                kinds.indexOf(filter).coerceAtLeast(0)) { filter = kinds[it] }
        }
        if(entries.isEmpty())item {EmptyState("暂无复制内容","从节点菜单中复制${filter?.editorLabel() ?: "动作、条件或触发器"}",controlIcon("material:ContentPaste"))}
        items(entries,key={it.id}) { entry ->
            Card(Modifier.fillMaxWidth().animateItem().testTag("clipboard_entry_${entry.id}"),insideMargin=PaddingValues(12.dp),onClick={
                if(route.target==null)preview=entry
                else if(!pasting) {
                    pasting=true
                    vm.work {
                        try {
                            entry.fragment.component?.let {vm.repo.capability(it)}
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                val session=checkNotNull(vm.repo.edits.find(route.draftKey)) {"编辑会话已结束"}
                                if (route.target.containerId.isNotBlank() && !NodeTree.canInsertPresentationFragment(session.working.value, route.target.containerId, entry.fragment)) {
                                    vm.notice.value = "已达弹窗 / 通知嵌套层级上限，请使用「绑定已有指令」复用复杂流程。"
                                    return@withContext
                                }
                                session.transform { it.insertNode(route.target, entry.fragment) }
                                back()
                            }
                        } finally {pasting=false}
                    }
                }
            }) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                        Text(nodeTitle(entry.fragment,vm),style=MiuixTheme.textStyles.headline2,fontWeight=FontWeight.Medium,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Text(entry.fragment.configuredSummary(entry.fragment.component?.let(vm.repo::cachedCapability)).ifBlank {entry.fragment.kind.editorLabel()},style=MiuixTheme.textStyles.footnote1,
                            color=MiuixTheme.colorScheme.onSurfaceVariantSummary,maxLines=2,overflow=TextOverflow.Ellipsis)
                    }
                    val entryLabel = nodeTitle(entry.fragment, vm)
                    EditorIcon("Delete","删除复制记录",enabled=!pasting,click={
                        if (undo != null) {
                            pendingDeleteIds = pendingDeleteIds + entry.id
                            undo.showUndo(
                                message = "已删除「$entryLabel」",
                                onUndo = { pendingDeleteIds = pendingDeleteIds - entry.id },
                                onCommit = {
                                    pendingDeleteIds = pendingDeleteIds - entry.id
                                    CommandClipboard.remove(entry.id)
                                },
                            )
                        } else {
                            CommandClipboard.remove(entry.id)
                        }
                    })
                }
            }
        }
    }
    RetainedPopup(preview) { entry,visible,finished ->
        FormOverlayDialog(scrollHeader=true, show=visible,title=nodeTitle(entry.fragment,vm),onDismissRequest={preview=null},onDismissFinished=finished) {
            FormDialogBody(actions={ TextButton("关闭",{preview=null},Modifier.fillMaxWidth()) }) {
                Text(entry.fragment.preview.ifBlank {"未填写内容"},style=MiuixTheme.textStyles.body2)
                val note=entry.fragment.node?.note ?: entry.fragment.trigger?.note.orEmpty()
                if(note.isNotEmpty())HintText(note)
            }
        }
    }
}

/** Preserve full labels and native selection/scrolling at the user's font scale. */
@Composable private fun ClipboardFilterTabs(labels: List<String>, selected: Int, select: (Int) -> Unit) {
    HukoriSegmentedTabRow(labels = labels, selected = selected, onSelect = select, tagPrefix = "clipboard_filter")
}
