package com.hewei.hukori.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import com.hewei.hukori.dialog.ClipboardHistoryActions
import com.hewei.hukori.dialog.ClipboardHistoryUiState
import com.hewei.hukori.dialog.ClipboardSheetContent
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*

@Composable internal fun rememberClipboardHistory(vm: HukoriViewModel, durableEditor: Boolean = false, statsOnly: Boolean = false): ClipboardHistoryUiState? {
    val runtime by vm.repo.runtime.collectAsState()
    val client = remember(runtime) { vm.repo.client }
    // SavedState contains only this identity. The ViewModel owns rotation; Repository owns process recovery.
    val session = rememberSaveable { java.util.UUID.randomUUID().toString() }
    val state = remember(client, session) { client?.let { vm.clipboardSession(session, it, durableEditor, statsOnly) } }
    val context = LocalContext.current
    val activity = remember(context) {
        generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
            .filterIsInstance<android.app.Activity>().firstOrNull()
    }
    val active = LocalEntryActive.current && LocalHukoriContentActive.current
    SideEffect { state?.interactive = active }
    DisposableEffect(state, session, activity) {
        onDispose {
            state?.interactive = false
            if (state != null && activity?.isChangingConfigurations != true) vm.releaseClipboardSession(session, state)
        }
    }
    return state
}

@Composable internal fun GlobalClipboardPage(vm: HukoriViewModel, back: () -> Unit, open: (Route) -> Unit) {
    val state = rememberClipboardHistory(vm, durableEditor = true)
    if (state == null) {
        PageList("全局剪贴板", back) { item { HintText("系统运行服务尚未连接，连接后可以查看和管理剪贴板历史。", true) } }
        return
    }
    fun leave() { if (!state.back()) back() }
    BackHandler(LocalEntryActive.current) { leave() }
    SearchPage("全局剪贴板", { state.query.text }, { state.filter(state.query.copy(text = it)) },
        searchLabel = "搜索剪贴板", back = ::leave, showSearchAction = !state.editing && state.confirmation.isEmpty(),
        onSearchVisibility = { state.searchVisible = it }, searchScrollOffset = {
            if (state.listState.firstVisibleItemIndex > 0) Float.MAX_VALUE else state.listState.firstVisibleItemScrollOffset.toFloat()
        }, actions = {
            if (!state.editing && state.confirmation.isEmpty())
                ClipboardHistoryActions(state, { open(Route.GlobalClipboardSettings) }, showSearch = false)
        }) { padding, _ ->
        ClipboardSheetContent(state, compact = false,
            modifier = Modifier.fillMaxSize().padding(padding).imePadding(), inlineSearch = false,
            tabs = {
                val selected = when {
                    state.query.scope == GlobalClipboardScope.PINNED -> 1
                    GlobalClipboardEntryKind.TEXT in state.query.kinds -> 2
                    GlobalClipboardEntryKind.IMAGE in state.query.kinds -> 3
                    GlobalClipboardEntryKind.LINK in state.query.kinds -> 4
                    else -> 0
                }
                HukoriSegmentedTabRow(listOf("全部", "置顶", "文本", "图片", "链接"), selected, { index ->
                    state.filter(state.query.copy(scope = if (index == 1) GlobalClipboardScope.PINNED else GlobalClipboardScope.DEFAULT,
                        kinds = when (index) {
                            2 -> setOf(GlobalClipboardEntryKind.TEXT, GlobalClipboardEntryKind.HTML)
                            3 -> setOf(GlobalClipboardEntryKind.IMAGE)
                            4 -> setOf(GlobalClipboardEntryKind.LINK)
                            else -> emptySet()
                        }))
                }, Modifier.padding(horizontal = 12.dp), "global_clipboard_tabs")
            })
    }
}
