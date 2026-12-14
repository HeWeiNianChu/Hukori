package com.hewei.hukori.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import com.hewei.hukori.dialog.ClipboardHistoryActions
import com.hewei.hukori.dialog.ClipboardHistoryUiState
import com.hewei.hukori.dialog.ClipboardSheetContent
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic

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
    GlobalClipboardHistoryPage(state, back) { open(Route.GlobalClipboardSettings) }
}

@Composable internal fun GlobalClipboardHistoryPage(
    state: ClipboardHistoryUiState,
    back: () -> Unit,
    settings: () -> Unit,
) {
    fun leave() { if (!state.back()) back() }
    BackHandler(LocalEntryActive.current) { leave() }
    val browseList = state.listState
    val searchList = rememberLazyListState()
    val scroll = MiuixScrollBehavior()
    val showFilters = !state.editing && state.confirmation.isEmpty()
    val onOverscroll: (Float) -> Unit = remember(scroll.state) { { scroll.state.overscrollOffset = it } }
    LaunchedEffect(showFilters) { scroll.state.overscrollOffset = 0f }
    SearchPage(
        title = "全局剪贴板",
        query = { state.query.text },
        onQueryChange = { if (state.query.text != it) state.filter(state.query.copy(text = it)) },
        searchLabel = "搜索剪贴板",
        back = ::leave,
        showSearchAction = showFilters,
        onSearchVisibility = { state.searchVisible = it },
        searchScrollOffset = {
            if (searchList.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchList.firstVisibleItemScrollOffset.toFloat()
        },
        scrollBehavior = scroll,
        isContentScrolled = showFilters && browseList.canScrollBackward,
        contentOwnsScrollConnection = true,
        actions = { if (showFilters) ClipboardHistoryActions(state, settings, showSearch = false) },
        extra = {
            HukoriReveal(showFilters, scene = HukoriDisclosureScene.DependentField) {
                ClipboardHistoryFilters(state)
            }
        },
    ) { padding, searching ->
        // Reserve room above fixed controls. The bare list can scroll underneath the pinned tabs.
        val scrollUnder = !searching && showFilters && state.selected.isEmpty() && state.error.isEmpty()
        val top = padding.calculateTopPadding()
        val listModifier = if (searching) Modifier else Modifier.scrollEndHaptic()
            .overScrollVertical(onOffsetChanged = onOverscroll)
            .nestedScroll(scroll.nestedScrollConnection)
        ClipboardSheetContent(
            state = state,
            compact = false,
            modifier = Modifier.fillMaxSize()
                .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal))
                .padding(top = if (scrollUnder) 0.dp else top, bottom = padding.calculateBottomPadding())
                .imePadding(),
            inlineSearch = false,
            listState = if (searching) searchList else browseList,
            listModifier = listModifier,
            listTopInset = if (scrollUnder) top else 0.dp,
        )
    }
}

@Composable private fun ClipboardHistoryFilters(state: ClipboardHistoryUiState) {
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val selected = when {
        state.query.scope == GlobalClipboardScope.PINNED -> 1
        GlobalClipboardEntryKind.TEXT in state.query.kinds -> 2
        GlobalClipboardEntryKind.IMAGE in state.query.kinds -> 3
        GlobalClipboardEntryKind.LINK in state.query.kinds -> 4
        else -> 0
    }
    HukoriSegmentedTabRow(
        labels = listOf("全部", "置顶", "文本", "图片", "链接"),
        selected = selected,
        onSelect = select@{ index ->
            if (!alive || !active || state.editing || state.confirmation.isNotEmpty() || index == selected) return@select
            val kinds = when (index) {
                2 -> setOf(GlobalClipboardEntryKind.TEXT, GlobalClipboardEntryKind.HTML)
                3 -> setOf(GlobalClipboardEntryKind.IMAGE)
                4 -> setOf(GlobalClipboardEntryKind.LINK)
                else -> emptySet()
            }
            val scope = if (index == 1) GlobalClipboardScope.PINNED else GlobalClipboardScope.DEFAULT
            state.filter(state.query.copy(scope = scope, kinds = kinds))
        },
        modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 6.dp),
        tagPrefix = "global_clipboard_tabs",
    )
}
