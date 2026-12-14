package com.hewei.hukori.ui

import androidx.compose.ui.draw.drawBehind
import com.hewei.hukori.ui.design.AdaptiveTopAppBar
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import com.hewei.hukori.ui.design.*
import com.hewei.hukori.ui.design.glass.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import top.yukonga.miuix.kmp.utils.MiuixPopupUtils.Companion.MiuixPopupHost
import androidx.compose.ui.zIndex
import top.yukonga.miuix.kmp.glass.GlassCardDefaults
import top.yukonga.miuix.kmp.glass.GlassSearchOverlay
import top.yukonga.miuix.kmp.glass.GlassSearchOverlayDefaults
import top.yukonga.miuix.kmp.glass.glassSearchBarTransition
import top.yukonga.miuix.kmp.glass.rememberGlassSearchBarAlpha

val LocalSearchVisibility = staticCompositionLocalOf<(Boolean)->Unit> { {} }
// Only page activity readers need to update when the selected tab changes.
val LocalPageActive = compositionLocalOf { true }

@Composable internal fun HukoriPage(title: String, back: (() -> Unit)? = null,
    scroll: ScrollBehavior = MiuixScrollBehavior(), actions: @Composable RowScope.() -> Unit = {},
    bottom: @Composable () -> Unit = {}, floating: @Composable () -> Unit = {}, fixedTitle: Boolean = false,
    contentOwnsScrollConnection: Boolean = false,
    isContentScrolled: Boolean? = null,
    content: @Composable (PaddingValues) -> Unit) {
    val backdrop = rememberHukoriBackdrop()
    val appearance = LocalAppearance.current
    val navigation: @Composable () -> Unit = {
        if (back != null) BackNavigationIcon(onClick = back)
    }
    Scaffold(contentWindowInsets = pageContentInsets, modifier = Modifier.fillMaxSize().then(if (fixedTitle || contentOwnsScrollConnection) Modifier else Modifier.nestedScroll(scroll.nestedScrollConnection)),
        containerColor = MiuixTheme.colorScheme.surface,
        topBar = { HukoriBlurredBar(backdrop) { blurred ->
            val barColor = if (blurred) Color.Transparent else MiuixTheme.colorScheme.surface
            AdaptiveTopAppBar(title = title, scrollBehavior = scroll, isContentScrolled = isContentScrolled, color = barColor,
                navigationIcon = navigation, actions = actions, bottomContent = bottom, fixedTitle = fixedTitle)
        } }, floatingActionButton = floating) { padding ->
        CompositionLocalProvider(LocalBarBackdrop provides backdrop) {
            Box(Modifier.fillMaxSize()
                .then(if (appearance.samplesBackdrop) backdrop?.captureModifier ?: Modifier else Modifier)) { content(padding) }
        }
    }
}
@Composable internal fun PageList(title: String, back: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}, overlay: @Composable () -> Unit = {},
    listState: LazyListState = rememberLazyListState(),
    topBarBottom: @Composable () -> Unit = {},
    content: LazyListScope.() -> Unit) {
    val bottom = if(back == null) LocalFloatingBarInset.current else pageBottomInset + 12.dp
    val scroll = MiuixScrollBehavior()
    val onOverscroll: (Float) -> Unit = remember(scroll.state) { { scroll.state.overscrollOffset = it } }
    val contentScrolled by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    HukoriPage(title, back, scroll = scroll, actions = actions, bottom = topBarBottom, contentOwnsScrollConnection = true, isContentScrolled = contentScrolled) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize()
            .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal)).imePadding()) {
            val side = if (rememberIsWideScreen()) ((maxWidth - 800.dp) / 2).coerceAtLeast(12.dp) else 12.dp
            LazyColumn(Modifier.fillMaxSize().scrollEndHaptic().overScrollVertical(onOffsetChanged = onOverscroll)
                .nestedScroll(scroll.nestedScrollConnection), state = listState, overscrollEffect = null,
                contentPadding = PaddingValues(
                    start = side,
                    end = side,
                    top = padding.calculateTopPadding() + 8.dp,
                    bottom = padding.calculateBottomPadding() + bottom + 24.dp,
                ),
                content = { content(SpacedPageItems(this)) })
        }
        overlay()
    }
}
@Composable internal fun DetailPage(title: String, back: () -> Unit, content: LazyListScope.() -> Unit) = PageList(title, back, content = content)
@Composable internal fun GroupCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) =
    Card(modifier.fillMaxWidth(), insideMargin = PaddingValues(16.dp), content = content)
@Composable internal fun LoadingPlaceholder() {
    Box(Modifier.fillMaxWidth().height(84.dp), contentAlignment = Alignment.Center) {
        InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp)
    }
}
@Composable internal fun MetaText(text:String,error:Boolean=false,modifier:Modifier=Modifier) = Text(text,modifier,
    style=MiuixTheme.textStyles.footnote1,color=if(error)MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary)
private object PageHeading
private object PageField

/** Each item owns its trailing gap; headings and fields never acquire a second list gap. */
private class SpacedPageItems(private val target: LazyListScope) : LazyListScope by target {
    override fun item(key: Any?, contentType: Any?, content: @Composable LazyItemScope.() -> Unit) {
        target.item(key, contentType) {
            val scope = this
            Column(Modifier.fillMaxWidth().formItemGap(if(contentType == PageHeading || contentType == PageField) 0.dp else 12.dp)) {
                content(scope)
            }
        }
    }
    override fun items(count: Int, key: ((Int) -> Any)?, contentType: (Int) -> Any?, itemContent: @Composable LazyItemScope.(Int) -> Unit) {
        target.items(count, key, contentType) { index ->
            val scope = this
            Column(Modifier.fillMaxWidth().formItemGap(12.dp)) { itemContent(scope, index) }
        }
    }
}
internal fun LazyListScope.sectionTitle(text: String) {
    item(contentType = PageHeading) { SectionTitle(text) }
}
internal fun LazyListScope.fieldItem(content: @Composable LazyItemScope.() -> Unit) {
    item(contentType = PageField, content = content)
}
@Composable internal fun SectionTitle(text: String) = SmallTitle(text, modifier=Modifier.formContent(FormContentKind.SECTION), insideMargin = PaddingValues(horizontal = 16.dp, vertical = 8.dp))

internal val DescriptionBlock = SemanticsPropertyKey<Boolean>("HukoriDescriptionBlock")
@Composable internal fun HintText(text: String, error: Boolean = false, modifier: Modifier = Modifier, continuation: String? = null) {
    HintSurface(modifier) {
        Column(Modifier.padding(horizontal=16.dp,vertical=12.dp)) {
            HintBody(text, error)
            val extra = rememberPopupSnapshot(!continuation.isNullOrBlank(), continuation.orEmpty())
            HukoriReveal(!continuation.isNullOrBlank(), scene = if (error) HukoriDisclosureScene.ValidationMessage else HukoriDisclosureScene.InlineHelp) {
                HintBody(extra, error, Modifier.padding(top=12.dp))
            }
        }
    }
}

/** The existing description surface resizes at full opacity; only its short prose fades. */
@Composable internal fun InlineHelpText(visible: Boolean, text: String, modifier: Modifier = Modifier) {
    HintSurface(modifier) {
        HukoriReveal(visible, scene = HukoriDisclosureScene.InlineHelp) {
            HintBody(text, modifier = Modifier.padding(horizontal=16.dp,vertical=12.dp))
        }
    }
}

@Composable private fun HintSurface(modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = MiuixTheme.colorScheme
    val background = when {
        LocalDialogDescription.current && com.hewei.hukori.ui.design.LocalHukoriGlassInputSurface.current ->
            GlassCardDefaults.color()
        LocalDialogDescription.current ->
            if (colors.background.luminance() < 0.5f) colors.surfaceContainerHighest else colors.surfaceContainerHigh
        else -> colors.surfaceContainer
    }
    Card(modifier.fillMaxWidth().formContent(FormContentKind.SECTION).semantics { this[DescriptionBlock] = true },
        colors=CardDefaults.defaultColors(color=background), content=content)
}

@Composable private fun HintBody(text: String, error: Boolean = false, modifier: Modifier = Modifier) {
    val color = if (error) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.onSurfaceVariantSummary
    Column(modifier) {
        text.split(Regex("\\n[ \\t]*\\n")).filter(String::isNotBlank).forEachIndexed { index, paragraph ->
            Text(paragraph, Modifier.padding(top=if(index==0) 0.dp else 12.dp), fontSize=13.sp, color=color)
        }
    }
}
@Composable internal fun EditorField(
    label: String,
    value: String,
    multiline: Boolean = false,
    reference: Boolean = false,
    referenceKey: String = label,
    referenceHistory: InputEditHistory? = null,
    referenceActive: () -> Boolean = { true },
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    imeAction: ImeAction? = null,
    change: (String) -> Unit,
) {
    val active by rememberUpdatedState(com.hewei.hukori.ui.design.LocalHukoriContentActive.current && LocalEntryActive.current)
    val latest by rememberUpdatedState(change)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val guarded: (String) -> Unit = { if (active && alive) latest(it) }
    val resolvedKeyboardOptions = remember(keyboardOptions, imeAction) {
        if (imeAction != null && imeAction != keyboardOptions.imeAction) {
            keyboardOptions.copy(imeAction = imeAction)
        } else {
            keyboardOptions
        }
    }
    if (reference && LocalReferenceEditor.current != null) ReferenceInput(label, value, multiline, referenceKey, referenceHistory, referenceActive, resolvedKeyboardOptions, guarded)
    else com.hewei.hukori.ui.design.HukoriLabelledInputLayout(
        label = label,
        modifier = Modifier.fillMaxWidth()
            .padding(bottom = if (LocalFormLayoutOwnsSpacing.current) 0.dp else 6.dp),
    ) { geometry ->
        HukoriTextField(
            value,
            guarded,
            Modifier.fillMaxWidth().formContent(FormContentKind.FIELD).semantics { this[FormGeometryKey] = "field" },
            label = label,
            singleLine = !multiline,
            maxLines = if (multiline) 6 else 1,
            keyboardOptions = resolvedKeyboardOptions,
            geometry = geometry,
        )
    }
}
@Composable internal fun EditorToggle(label: String,value: Boolean,change: (Boolean)->Unit) =
    FormSwitchPreference(title = label,checked = value,onCheckedChange = change)
@Composable internal fun LabelChoices(items: List<Pair<String,String>>, value: String, choose: (String)->Unit) {
    CapabilityChoice("选择",value,items.map{it.first},{id->items.first{it.first==id}.second},choose)
}
@Composable internal fun EmptyState(title: String, summary: String, icon: ImageVector = AppSymbols.Layers) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp,vertical = 48.dp),horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon,null,Modifier.size(42.dp),tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
        Text(title,style = MiuixTheme.textStyles.title4)
        Text(summary,style = MiuixTheme.textStyles.body2,color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}
@Composable internal fun ConfirmDialog(show: Boolean,title: String,summary: String,dismiss: ()->Unit,confirm: ()->Unit) {
    var mounted by remember { mutableStateOf(show) }
    val currentShow by rememberUpdatedState(show)
    if (show && !mounted) mounted = true
    if (!mounted) return
    val snapshot = rememberPopupSnapshot(show, title to summary)
    val action = rememberPopupAction(show)
    val currentAction by rememberUpdatedState(action)
    val active by rememberUpdatedState(show && LocalEntryActive.current && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun acceptsInput() = alive && active && currentAction === action
    fun cancel() { if(acceptsInput())action.execute(dismiss) }
    FormOverlayDialog(show = show && !action.pending, title = snapshot.first, summary = snapshot.second,
        onDismissRequest = ::cancel, onDismissFinished = { action.finish(); if (!currentShow) mounted = false }) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            HukoriDialogButton("取消", ::cancel, Modifier.weight(1f), enabled = !action.pending)
            HukoriDialogButton("确认", { if (acceptsInput() && action.execute(confirm)) dismiss() }, Modifier.weight(1f),
                enabled = !action.pending, primary = true)
        }
    }
}

/** Keep search results behind the native header without reading animated insets in composition. */
@Composable internal fun searchResultPadding(insets: PaddingValues, bottomExtra: Dp = 0.dp, top: Dp = 12.dp): PaddingValues =
    remember(insets, bottomExtra, top) { object : PaddingValues {
        override fun calculateLeftPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) = insets.calculateLeftPadding(layoutDirection) + 12.dp
        override fun calculateRightPadding(layoutDirection: androidx.compose.ui.unit.LayoutDirection) = insets.calculateRightPadding(layoutDirection) + 12.dp
        override fun calculateTopPadding() = insets.calculateTopPadding() + top
        override fun calculateBottomPadding() = insets.calculateBottomPadding() + 12.dp + bottomExtra
    } }

/** Browse-first management list with a top-bar search icon expanding GlassSearchOverlay at the top. */
@Composable internal fun OverlaySearchList(
    title: String,
    query: String,
    onQueryChange: (String) -> Unit,
    searchLabel: String = "搜索标题或描述",
    back: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
    overlay: @Composable () -> Unit = {},
    content: LazyListScope.(Boolean) -> Unit,
) {
    val bottom = if (back == null) LocalFloatingBarInset.current else pageBottomInset + 12.dp
    val browseList = androidx.compose.foundation.lazy.rememberLazyListState()
    val searchList = androidx.compose.foundation.lazy.rememberLazyListState()
    SearchPage(
        title = title,
        query = query,
        onQueryChange = onQueryChange,
        searchLabel = searchLabel,
        back = back,
        actions = actions,
        searchScrollOffset = {
            if (searchList.firstVisibleItemIndex > 0) Float.MAX_VALUE else searchList.firstVisibleItemScrollOffset.toFloat()
        },
    ) { padding, searching ->
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal))
                .imePadding(),
        ) {
            val side = if (rememberIsWideScreen()) ((maxWidth - 800.dp) / 2).coerceAtLeast(12.dp) else 12.dp
            val listPadding = if (searching) {
                searchResultPadding(padding, bottomExtra = bottom + 12.dp, top = 8.dp)
            } else {
                PaddingValues(
                    start = side,
                    end = side,
                    top = padding.calculateTopPadding() + 8.dp,
                    bottom = padding.calculateBottomPadding() + bottom + 24.dp,
                )
            }
            LazyColumn(
                Modifier.fillMaxSize().scrollEndHaptic().overScrollVertical(),
                state = if (searching) searchList else browseList,
                overscrollEffect = null,
                contentPadding = listPadding,
                content = { content(SpacedPageItems(this), searching) },
            )
        }
        if (!searching) overlay()
    }
}

/** High-frequency picker/search page with a stationary compact top search bar. */
@Composable internal fun StationarySearchPage(title: String, query: String, onQueryChange: (String)->Unit,
    searchLabel: String = "搜索标题或描述", actions: @Composable RowScope.()->Unit = {},
    back: (() -> Unit)? = null, extra: @Composable ()->Unit = {},
    onSearchVisibility: (Boolean)->Unit = {},
    content: @Composable (PaddingValues, Boolean)->Unit) {
    SearchPage(title = title, query = { query }, onQueryChange = onQueryChange,
        searchLabel = searchLabel, actions = actions, back = back, extra = extra,
        onSearchVisibility = onSearchVisibility, stationary = true, content = content)
}

/** Native search rendering with an external query/draft owner and caller-owned list position. */
@Composable internal fun SearchPage(title: String, query: String, onQueryChange: (String)->Unit,
    searchLabel: String = "搜索标题或描述", actions: @Composable RowScope.()->Unit = {},
    back: (() -> Unit)? = null, extra: @Composable ()->Unit = {},
    onSearchVisibility: (Boolean)->Unit = {}, showEmptyQuery: Boolean = true,
    stationary: Boolean = false, showSearchAction: Boolean = true,
    searchScrollOffset: () -> Float = { 0f },
    showSearchBar: Boolean = true,
    scrollBehavior: ScrollBehavior? = null,
    isContentScrolled: Boolean? = null,
    contentOwnsScrollConnection: Boolean = false,
    content: @Composable (PaddingValues, Boolean)->Unit) {
    SearchPage(title = title, query = { query }, onQueryChange = onQueryChange,
        searchLabel = searchLabel, actions = actions, back = back, extra = extra,
        onSearchVisibility = onSearchVisibility, showEmptyQuery = showEmptyQuery,
        stationary = stationary, showSearchAction = showSearchAction,
        searchScrollOffset = searchScrollOffset, showSearchBar = showSearchBar,
        scrollBehavior = scrollBehavior, isContentScrolled = isContentScrolled,
        contentOwnsScrollConnection = contentOwnsScrollConnection, content = content)
}

/** Read query text in the search surface so edits do not invalidate the page chrome. */
@Composable internal fun SearchPage(title: String, query: () -> String, onQueryChange: (String)->Unit,
    searchLabel: String = "搜索标题或描述", actions: @Composable RowScope.()->Unit = {},
    back: (() -> Unit)? = null, extra: @Composable ()->Unit = {},
    onSearchVisibility: (Boolean)->Unit = {}, showEmptyQuery: Boolean = true,
    stationary: Boolean = false, showSearchAction: Boolean = true,
    searchScrollOffset: () -> Float = { 0f },
    showSearchBar: Boolean = true,
    scrollBehavior: ScrollBehavior? = null,
    isContentScrolled: Boolean? = null,
    contentOwnsScrollConnection: Boolean = false,
    content: @Composable (PaddingValues, Boolean)->Unit) {
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val active = LocalPageActive.current
    val notifySearchVisibility by rememberUpdatedState(onSearchVisibility)
    val changeQuery by rememberUpdatedState(onQueryChange)
    val acceptsInput by rememberUpdatedState(active && LocalEntryActive.current &&
        com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    if (stationary) {
        var expanded by rememberSaveable { mutableStateOf(false) }
        val barScroll = scrollBehavior ?: MiuixScrollBehavior()
        LaunchedEffect(Unit) { notifySearchVisibility(false) }
        HukoriPage(title = title, back = back, scroll = barScroll, actions = actions, fixedTitle = true,
            contentOwnsScrollConnection = contentOwnsScrollConnection, isContentScrolled = isContentScrolled, bottom = {
            Column {
                HukoriReveal(showSearchBar, scene = HukoriDisclosureScene.DependentField) {
                    AppSearchBar(
                        query = query(),
                        onQueryChange = { if (alive && acceptsInput) changeQuery(it) },
                        expanded = expanded,
                        onExpandedChange = { if (alive && acceptsInput) expanded = it },
                        label = searchLabel,
                        onSearch = {},
                        onCancel = { if (alive && acceptsInput) changeQuery("") },
                        modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
                        inputModifier = Modifier.testTag("home_search_query"),
                        cancelModifier = Modifier.testTag("home_search_cancel"),
                        consumeBack = true,
                    )
                }
                extra()
            }
        }) { padding ->
            content(padding, false)
        }
        return
    }
    var searchExpanded by rememberSaveable { mutableStateOf(false) }
    val pageActive by rememberUpdatedState(active)
    val setChrome = LocalSearchVisibility.current
    val scroll = scrollBehavior ?: MiuixScrollBehavior()
    val backdrop = rememberHukoriBackdrop()
    val appearance = LocalAppearance.current
    val useGlass = appearance.usesGlass
    val blurEnabled = glassEffectsActive(useGlass)
    val barAlpha = rememberGlassSearchBarAlpha(searchExpanded && useGlass)
    val searchTopInsets = WindowInsets.systemBars
        .union(WindowInsets.captionBar)
        .union(WindowInsets.displayCutout)
        .only(WindowInsetsSides.Top)
    val searchBarSpace = GlassSearchOverlayDefaults.BarHeight + GlassSearchOverlayDefaults.VerticalPadding * 2

    LaunchedEffect(searchExpanded) {
        notifySearchVisibility(searchExpanded)
        if (pageActive) setChrome(searchExpanded)
        if (!searchExpanded) changeQuery("")
    }
    LaunchedEffect(active) {
        if (active) setChrome(searchExpanded)
    }
    DisposableEffect(active) { onDispose { if (active) setChrome(false) } }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            contentWindowInsets = pageContentInsets,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = if (useGlass) barAlpha.value else 1f }
                .then(if (searchExpanded) Modifier.clearAndSetSemantics { } else Modifier)
                .then(if (contentOwnsScrollConnection) Modifier else Modifier.nestedScroll(scroll.nestedScrollConnection)),
            containerColor = MiuixTheme.colorScheme.surface,
            topBar = {
                HukoriBlurredBar(backdrop) { blurred ->
                    AdaptiveTopAppBar(
                        title = title,
                        contentModifier = if (useGlass) {
                            Modifier.glassSearchBarTransition(
                                expanded = searchExpanded,
                                blurEnabled = blurEnabled,
                            ) { 1f }
                        } else {
                            Modifier
                        },
                        scrollBehavior = scroll,
                        isContentScrolled = isContentScrolled,
                        color = if (blurred) Color.Transparent else MiuixTheme.colorScheme.surface,
                        navigationIcon = { if (back != null) BackNavigationIcon(onClick = back) },
                        actions = {
                            if (showSearchAction) {
                                TopBarIconButton(
                                    onClick = { if (alive && acceptsInput && !searchExpanded) searchExpanded = true },
                                    icon = AppSymbols.Search,
                                    contentDescription = searchLabel,
                                    modifier = Modifier.testTag("home_search_anchor"),
                                    enabled = acceptsInput,
                                )
                            }
                            actions()
                        },
                        bottomContent = extra,
                    )
                }
            },
            popupHost = {
                Box(Modifier.fillMaxSize().zIndex(6f)) { MiuixPopupHost() }
            },
        ) { padding ->
            CompositionLocalProvider(LocalBarBackdrop provides backdrop) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .then(if (appearance.samplesBackdrop) backdrop?.captureModifier ?: Modifier else Modifier),
                ) {
                    content(padding, false)
                }
            }
        }
        val horizontalCutout = Modifier.windowInsetsPadding(
            WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal),
        )
        // Defer mounting the hidden search overlay (and its extra LayerBackdrop/TextFieldState)
        // until after the first two frames settle, or immediately if search is opened earlier.
        var searchOverlayMounted by rememberSaveable { mutableStateOf(searchExpanded) }
        if (searchExpanded && !searchOverlayMounted) searchOverlayMounted = true
        LaunchedEffect(active) {
            if (active && !searchOverlayMounted) {
                withFrameNanos { }
                withFrameNanos { }
                searchOverlayMounted = true
            }
        }
        if (searchOverlayMounted) {
        if (useGlass) {
            GlassSearchOverlay(
                expanded = searchExpanded,
                onDismissRequest = { searchExpanded = false },
                scrollMaterialThreshold = GlassSearchOverlayDefaults.VerticalPadding + 6.dp,
                label = searchLabel,
                scrollOffset = searchScrollOffset,
                topInsets = searchTopInsets,
                blurEnabled = blurEnabled,
                horizontalInsetsModifier = horizontalCutout,
                searchIcon = AppSymbols.Search,
                closeIcon = AppSymbols.Close,
            ) { overlayQuery ->
                LaunchedEffect(overlayQuery) {
                    if (alive && acceptsInput && searchExpanded) changeQuery(overlayQuery)
                }
                val topInsetsPadding = searchTopInsets.asPaddingValues()
                val searchContentPadding = remember(topInsetsPadding, searchBarSpace) {
                    object : PaddingValues {
                        override fun calculateLeftPadding(layoutDirection: LayoutDirection) = 0.dp
                        override fun calculateRightPadding(layoutDirection: LayoutDirection) = 0.dp
                        override fun calculateTopPadding() = topInsetsPadding.calculateTopPadding() + searchBarSpace
                        override fun calculateBottomPadding() = 0.dp
                    }
                }
                if (showEmptyQuery || overlayQuery.isNotBlank()) {
                    Box(Modifier.fillMaxSize()) { content(searchContentPadding, true) }
                }
            }
        } else {
            HukoriOrdinarySearchOverlay(
                expanded = searchExpanded,
                query = query(),
                onQueryChange = { if (alive && acceptsInput && searchExpanded) changeQuery(it) },
                onDismissRequest = { searchExpanded = false },
                label = searchLabel,
                topInsets = searchTopInsets,
                horizontalInsetsModifier = horizontalCutout,
                backHandler = { enabled, onBack -> TransientBackHandler(enabled && active, onBack) },
            ) { searchContentPadding ->
                if (showEmptyQuery || query().isNotBlank()) {
                    Box(Modifier.fillMaxSize()) { content(searchContentPadding, true) }
                }
            }
        }
        }
    }
}
@Composable internal fun ruleColor(name: String): Color {
    val primary = MiuixTheme.colorScheme.primary
    if (name.isBlank() || name == "blue") return primary
    return runCatching {
        if (name.startsWith("#")) Color(android.graphics.Color.parseColor(name)) else when (name) {
            "teal" -> Color(0xFF009F96); "green" -> Color(0xFF659855); "orange" -> Color(0xFFF18148)
            "pink" -> Color(0xFFD45E8C); "purple" -> Color(0xFF8866CD); "gray" -> Color(0xFF727985); else -> primary
        }
    }.getOrDefault(primary)
}

/** Keep popup content alive until Miuix's exit track finishes. Reopening cancels disposal. */
@Composable internal fun <T : Any> RetainedPopup(value: T?,content: @Composable (T,Boolean,()->Unit)->Unit) {
    var retained by remember { mutableStateOf(value) }
    val current by rememberUpdatedState(value)
    SideEffect { if(value != null) retained = value }
    retained?.let { item -> content(item,value != null) { if(current == null) retained = null } }
}
