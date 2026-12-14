package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.AppSymbols
import com.hewei.hukori.ui.design.HukoriDisclosureScene

// Input/focus/cancel row adapted from c001apk SearchScreen.kt (bggRGjQaUbCoE).
// Source attribution and AGPL-3.0 notice: THIRD_PARTY_NOTICES.md.

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.*
import com.hewei.hukori.ui.design.HukoriMotionGroup
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.LocalHukoriContentActive
import com.hewei.hukori.ui.editor.ShortcutCell
import io.github.rosemoe.sora.event.PublishSearchResultEvent
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.EditorSearcher
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.*
import com.hewei.hukori.ui.design.HukoriIconDropdownMenu
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** stopSearch publishes an event too; its count/index getters throw without an active query. */
internal fun CodeEditor.searchPosition(): Pair<Int, Int> = if (!isReleased && searcher.hasQuery())
    searcher.currentMatchedPositionIndex + 1 to searcher.matchedPositionCount else 0 to 0

@Composable internal fun EditorSearch(editor: CodeEditor?, editable: Boolean, onSearchActive: (Boolean) -> Unit, close: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var replacement by rememberSaveable { mutableStateOf("") }
    var replacing by rememberSaveable { mutableStateOf(false) }
    var mode by rememberSaveable { mutableIntStateOf(0) }
    var caseSensitive by rememberSaveable { mutableStateOf(false) }
    var count by remember { mutableIntStateOf(0) }
    var index by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf("") }
    var ready by remember { mutableStateOf(false) }
    val active = LocalHukoriContentActive.current
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val currentActive by rememberUpdatedState(active && alive)
    val currentReplacing by rememberUpdatedState(replacing)
    val reportSearch by rememberUpdatedState(onSearchActive)
    DisposableEffect(query, editor, active) {
        reportSearch(active && query.isNotEmpty())
        onDispose {reportSearch(false)}
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val queryFocus = remember { FocusRequester() }
    val replaceFocus = remember { FocusRequester() }
    fun cancel() {
        if (!alive || !currentActive) return
        query = ""; replacement = ""; expanded = false
        editor?.takeUnless { it.isReleased }?.searcher?.stopSearch()
        close()
    }
    fun refresh() {
        if (!alive || !currentActive) return
        val position = editor?.searchPosition() ?: (0 to 0); index = position.first; count = position.second
    }
    DisposableEffect(editor, active) {
        val source = editor?.takeIf { active && !it.isReleased }
        val receipt = source?.subscribeEvent(PublishSearchResultEvent::class.java) { _, _ -> refresh() }
        val selection = source?.subscribeEvent(io.github.rosemoe.sora.event.SelectionChangeEvent::class.java) { _, _ -> refresh() }
        onDispose {
            receipt?.unsubscribe(); selection?.unsubscribe()
            if (editor?.isReleased == false) editor.searcher.stopSearch()
        }
    }
    LaunchedEffect(editor, query, mode, caseSensitive, active) {
        if (editor == null || editor.isReleased) return@LaunchedEffect
        editor.searcher.stopSearch()
        if (!active) return@LaunchedEffect
        ready = false; error = ""; count = 0; index = 0
        if (query.isEmpty()) return@LaunchedEffect
        delay(150)
        if (editor.isReleased || !alive || !currentActive) return@LaunchedEffect
        try {
            val type = listOf(EditorSearcher.SearchOptions.TYPE_NORMAL, EditorSearcher.SearchOptions.TYPE_WHOLE_WORD, EditorSearcher.SearchOptions.TYPE_REGULAR_EXPRESSION)[mode]
            editor.searcher.search(query, EditorSearcher.SearchOptions(type, !caseSensitive)); ready = true
        } catch (invalid: IllegalArgumentException) {
            editor.searcher.stopSearch(); error = "表达式无效：${invalid.message.orEmpty()}"
        }
    }
    fun action(block: (EditorSearcher) -> Unit) {
        if (!alive || !currentActive || !ready || editor == null || editor.isReleased || !editor.searcher.hasQuery() || count == 0) return
        try { block(editor.searcher); refresh() }
        catch (invalid: RuntimeException) { error = invalid.message ?: "查找操作未完成" }
    }
    HukoriMotionGroup {
        Column(Modifier.fillMaxWidth().background(MiuixTheme.colorScheme.surface).testTag("editor_search_panel")) {
            AppSearchBar(query = query, onQueryChange = { if(alive && currentActive)query = it }, expanded = expanded, enabled = true,
                onExpandedChange = { if(alive && currentActive)expanded = it }, label = "查找", onSearch = {}, onCancel = ::cancel,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), forceCancel = replacing,
                inputModifier = Modifier.focusRequester(queryFocus).testTag("editor_search_query"),
                cancelModifier = Modifier.testTag("editor_search_cancel")) {
                HukoriReveal(replacing, scene = HukoriDisclosureScene.DependentField) {
                    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
                        InputField(query = replacement, onQueryChange = { if(alive && currentActive && currentReplacing)replacement = it }, enabled = true,
                            onSearch = { if(alive && currentActive && currentReplacing)action { it.replaceCurrentMatch(replacement) } },
                            expanded = expanded, onExpandedChange = { if(alive && currentActive && currentReplacing)expanded = it }, label = "替换为",
                            leadingIcon = { Icon(AppSymbols.Replace, null, Modifier.size(44.dp).padding(start = 16.dp, end = 8.dp)) },
                            modifier = Modifier.fillMaxWidth().focusRequester(replaceFocus)
                                .focusProperties { canFocus = alive && currentActive && currentReplacing }.testTag("editor_replace_query"))
                        LaunchedEffect(active, replacing) { if(active && replacing)replaceFocus.requestFocus() }
                    }
                }
            }
            Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val scale=androidx.compose.ui.platform.LocalDensity.current.fontScale.coerceAtLeast(1f)
                    val cellWidth=(40f * scale).dp
                    val modeWidth=(56f * scale).dp
                    val twoRows=maxWidth < (344f * scale + 8f).dp
                    val modes: @Composable () -> Unit = {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Box(Modifier.width(modeWidth).height(40.dp).testTag("editor_search_mode")) {
                                HukoriIconDropdownMenu(modifier=Modifier.fillMaxSize(),minWidth=56.dp,minHeight=40.dp,
                                    entry=DropdownEntry(listOf("普通","整词","正则").mapIndexed { i,label ->
                                        menuItem(label,AppSymbols.Search,selected=mode==i) {if(alive && currentActive)mode=i}
                                    })) {
                                    Row(horizontalArrangement=Arrangement.spacedBy(2.dp),verticalAlignment=Alignment.CenterVertically) {
                                        Text(listOf("普通","整词","正则")[mode],style=MiuixTheme.textStyles.footnote1,maxLines=1)
                                        Icon(AppSymbols.ExpandMore,"切换搜索模式",Modifier.size(14.dp),tint=MiuixTheme.colorScheme.onSurfaceVariantActions)
                                    }
                                }
                            }
                            Box(Modifier.width(cellWidth).height(40.dp).testTag("editor_search_case")) {
                                IconButton(onClick={if(alive && currentActive)caseSensitive=!caseSensitive},enabled=true,holdDownState=caseSensitive,minWidth=40.dp,minHeight=40.dp,
                                    modifier=Modifier.fillMaxSize().semantics {contentDescription="区分大小写";selected=caseSensitive}) {
                                    Text("Aa",fontSize=20.9.sp)
                                }
                            }
                            Spacer(Modifier.width(8.dp))
                            Text("$index / $count",Modifier.widthIn(min=48.dp).testTag("editor_search_count"),maxLines=1,
                                style=MiuixTheme.textStyles.footnote1,color=MiuixTheme.colorScheme.onSurfaceVariantSummary)
                        }
                    }
                    val controls: @Composable () -> Unit = {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            Box(Modifier.width(cellWidth).height(40.dp)) {
                                if(replacing)ShortcutCell("替换",text="替换",width=cellWidth,height=40.dp,
                                    enabled=editable && ready && count>0) {action {it.replaceCurrentMatch(replacement)}}
                            }
                            Box(Modifier.width(cellWidth).height(40.dp)) {
                                if(replacing)ShortcutCell("全部",text="全部",width=cellWidth,height=40.dp,
                                    enabled=editable && ready && count>0) {action {it.replaceAll(replacement)}}
                            }
                            ShortcutCell("上一处",AppSymbols.ChevronBackward,rotation=90f,width=40.dp,height=40.dp,
                                modifier=Modifier.testTag("editor_search_previous"),enabled=ready && count>0) {action {it.gotoPrevious()}}
                            ShortcutCell("下一处",AppSymbols.ChevronForward,rotation=90f,width=40.dp,height=40.dp,
                                modifier=Modifier.testTag("editor_search_next"),enabled=ready && count>0) {action {it.gotoNext()}}
                            ShortcutCell("展开替换",AppSymbols.Replace,width=40.dp,height=40.dp,enabled=editable,selected=replacing,
                                modifier=Modifier.testTag("editor_replace_toggle")) {
                                if (!alive || !currentActive) return@ShortcutCell
                                if(replacing)queryFocus.requestFocus()
                                replacing=!replacing
                            }
                        }
                    }
                    if(twoRows)Column {
                        modes()
                        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {controls()}
                    } else Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                        modes(); Spacer(Modifier.weight(1f)); controls()
                    }
                }
                if (error.isNotEmpty()) HintText(error, true, Modifier.padding(vertical = 4.dp))
            }
            HorizontalDivider(thickness = 1.dp)
        }
    }
}
