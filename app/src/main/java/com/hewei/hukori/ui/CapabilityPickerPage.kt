package com.hewei.hukori.ui

import com.hewei.hukori.data.instanceId
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonNull
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.glass.GlassTabRowDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixIndication
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.utils.scrollEndHaptic
import java.util.UUID

private val zeroConfigDirectAddProviders = setOf(
    SystemControls.WAKE,
    SystemControls.SLEEP,
    SystemControls.LOCK,
    ApplicationActions.PREVIOUS,
    ApplicationActions.NEXT,
)

@Composable internal fun CapabilityPickerPage(
    vm: HukoriViewModel, route: Route.Capabilities, back: () -> Unit, open: (Route) -> Unit,
) {
    val kind = requireNotNull(route.kind)
    val recentSlotKey = "recent:${kind.name.lowercase()}"
    val favoriteSlotKey = "favorite:${kind.name.lowercase()}"
    fun loadRecent(): List<String> =
        (vm.repo.catalogPreference(recentSlotKey) + vm.repo.catalogPreference("recent")).distinct()
    var text by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf(false) }
    var filter by rememberSaveable { mutableStateOf(PICKER_ALL) }
    var collapsed by rememberSaveable { mutableStateOf(vm.repo.pickerCollapsed(kind).toList()) }
    var searchCollapsed by remember(text, filter) { mutableStateOf(emptySet<String>()) }
    var recent by remember(kind) { mutableStateOf(loadRecent()) }
    var favorites by remember(kind) { mutableStateOf(vm.repo.catalogPreference(favoriteSlotKey).toList()) }
    var catalog by remember { mutableStateOf(vm.pickerCatalog.cached(kind)) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var selecting by remember { mutableStateOf(false) }
    var categoryNavigation by remember { mutableStateOf(false) }
    var appliedText by rememberSaveable { mutableStateOf("") }
    var info by remember { mutableStateOf<CapabilityCard?>(null) }
    val retainedInfo = rememberPopupSnapshot(info != null, info)
    fun toggleFavorite(card: CapabilityCard) {
        val next = if (card.id in favorites) favorites - card.id else listOf(card.id) + favorites
        favorites = next
        vm.repo.setCatalogPreference(favoriteSlotKey, next)
        vm.postNotice(if (card.id in next) "已将「${card.name}」加入常用" else "已将「${card.name}」移出常用")
    }
    val generation by vm.repo.generation.collectAsState()
    val connection by vm.repo.connection.collectAsState()
    val runtime by vm.state.collectAsState()
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val active by rememberUpdatedState(LocalEntryActive.current && LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun acceptsInput() = alive && active && !selecting
    val scroll = rememberLazyListState()
    val latestGeneration by rememberUpdatedState(generation)
    val latestConnection by rememberUpdatedState(connection)
    val containerId = route.insertion?.containerId.orEmpty()
    val ownerDraft = remember(route.draftKey) { vm.repo.edits.find(route.draftKey) }
    val ownerRule = ownerDraft?.working?.collectAsState()?.value
    val presentationNestingBlocked = remember(kind, containerId, ownerRule) {
        kind == CapabilityKind.ACTION && containerId.isNotBlank() && ownerRule != null &&
            !NodeTree.canAddPresentationChild(ownerRule, containerId)
    }
    fun nestingBlocked(card: CapabilityCard): Boolean =
        presentationNestingBlocked && NodeTree.isPresentationProvider(card.provider)

    LaunchedEffect(kind, generation, connection, retry) {
        loading = true
        loadError = ""
        try {
            val loaded = vm.pickerCatalog.load(kind, generation)
            ensureActive()
            if (generation == latestGeneration && connection == latestConnection) {
                catalog = loaded
                if (filter != PICKER_ALL && filter != PICKER_RECENT && filter != PICKER_FAVORITE && loaded.categories.none { it.key == filter }) filter = PICKER_ALL
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (generation == latestGeneration && connection == latestConnection) loadError = failure.message ?: "目录加载失败"
        } finally {
            if (generation == latestGeneration && connection == latestConnection) loading = false
        }
    }
    LaunchedEffect(text) {
        if (text.isNotEmpty()) delay(150)
        appliedText = text
    }
    LaunchedEffect(lifecycle, active) {
        if (active && lifecycle == Lifecycle.State.RESUMED) {
            // A covered category navigation has finished. A still-running node
            // preparation keeps its own busy flag until its coroutine completes.
            if (categoryNavigation) { selecting = false; categoryNavigation = false }
            recent = loadRecent()
            favorites = vm.repo.catalogPreference(favoriteSlotKey).toList()
        }
    }
    val groups = remember(catalog, filter, appliedText, recent, favorites) {
        catalog?.groups(filter, appliedText, recent, favorites).orEmpty()
    }
    val crossCategoryMatches = remember(catalog, filter, appliedText, groups) {
        if (filter == PICKER_ALL || appliedText.trim().isEmpty()) 0
        else {
            val total = catalog?.totalMatches(appliedText) ?: 0
            val current = groups.sumOf { it.cards.size }
            if (total > current) total else 0
        }
    }
    val hiddenGroups = if (text.isNotEmpty()) searchCollapsed else collapsed.toSet()
    fun setCollapsed(groups: Set<String>) {
        collapsed = groups.toList()
        vm.repo.setPickerCollapsed(kind, groups)
    }
    fun selectFilter(key: String) {
        if (!acceptsInput()) return
        filter = key
        if (text.isEmpty()) setCollapsed(collapsed.toSet() - key) else searchCollapsed -= key
        focus.clearFocus()
        keyboard?.hide()
        scope.launch { scroll.scrollToItem(0) }
    }
    fun select(card: CapabilityCard) {
        if (!acceptsInput()) return
        selecting = true
        if(card.id.startsWith("variable-group:")) { categoryNavigation = true; open(route.copy(variableScope=card.id.substringAfter(':')));return }
        if (nestingBlocked(card)) {
            selecting = false
            vm.postNotice("已达弹窗 / 通知嵌套层级上限，请返回使用「绑定已有指令」来组织多步交互。")
            return
        }
        focus.clearFocus()
        keyboard?.hide()
        scope.launch {
            try {
                val definition = withContext(Dispatchers.IO) { vm.repo.capability(CapabilityRef(card.id, card.version)) }
                if (!alive || !active) return@launch
                val id = UUID.randomUUID().toString()
                val ref = if (card.builtin) null else CapabilityRef(card.id, card.version,
                    definition.parameters.filter { it.defaultValue != JsonNull }.associate { it.key to it.defaultValue })
                val fragment = if (kind == CapabilityKind.TRIGGER) {
                    NodeFragment(kind, trigger = TriggerInstance(id = id, spec = requireNotNull(definition.trigger), component = ref))
                } else {
                    val body = FlowEditorLists.newEditorScript(definition)
                    NodeFragment(kind, node = body.copy(id = id, source = if (ref == null) body.source else "",
                        component = ref, shellChannel = vm.repo.snapshot.value.runtime.shellChannel))
                }
                val directAdd = card.builtin && kind == CapabilityKind.ACTION &&
                    definition.parameters.isEmpty() && definition.script?.provider in zeroConfigDirectAddProviders
                if (directAdd) {
                    val target = route.insertion ?: InsertionTarget(kind)
                    val session = withContext(Dispatchers.IO) { vm.repo.edits.obtain(route.draftKey) }
                    if (alive && active && !session.closed) {
                        session.transform { it.insertNode(target, fragment) }
                        vm.repo.setCatalogPreference(recentSlotKey, (listOf(card.id) + vm.repo.catalogPreference(recentSlotKey)).distinct().take(32))
                        vm.repo.setCatalogPreference("recent", (listOf(card.id) + vm.repo.catalogPreference("recent")).distinct().take(64))
                        vm.postNotice("已添加「${card.name}」")
                        back()
                    }
                    return@launch
                }
                openEditorDraft(acquire = {
                    vm.repo.edits.beginNode(route.draftKey, fragment, route.insertion ?: InsertionTarget(kind), card.id)
                }, discard = { it.discard() }) { pending ->
                    if(alive && active) { open(Route.CapabilityInstance(pending.key, pending.id, kind)); true } else false
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if(isActive && alive && active) vm.postNotice(failure.message ?: "添加失败，请重试")
            } finally { selecting = false }
        }
    }
    fun status(card: CapabilityCard) = SystemEventAvailability.warning(card, runtime)

    val categoryList = remember(catalog) {
        listOf(PICKER_ALL to "全部", PICKER_FAVORITE to "常用", PICKER_RECENT to "最近") + catalog?.categories.orEmpty().map { it.key to it.title }
    }
    val infoDialog: @Composable () -> Unit = {
        FormOverlayDialog(scrollHeader=true, show = info != null, title = retainedInfo?.name, onDismissRequest = { info = null }) {
            val isFav = retainedInfo?.id in favorites
            FormDialogBody(actions={
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    retainedInfo?.let { card ->
                        HukoriDialogButton(
                            if (isFav) "取消常用" else "加入常用",
                            { toggleFavorite(card) },
                            modifier = Modifier.weight(1f).testTag("picker_info_favorite"),
                        )
                    }
                    HukoriDialogButton("确定", { info = null }, modifier = Modifier.weight(1f).testTag("picker_info_confirm"),
                        primary = true)
                }
            }) {
                retainedInfo?.let { card -> meaningfulPickerDescription(card)?.let { HintText(it) } }
                retainedInfo?.let { card ->
                    if (nestingBlocked(card)) {
                        HintText("已达弹窗 / 通知嵌套层级上限（最多 1 层子容器），请返回使用「绑定已有指令」复用复杂流程。", true)
                    } else {
                        status(card)?.let { HintText(it.detail, true) }
                    }
                }
            }
        }
    }
    if(route.variableScope.isNotEmpty()) {
        VariableOperationsPage(
            scope = route.variableScope,
            cards = catalog?.cards.orEmpty().filter { variablePickerScope(it.provider) == route.variableScope },
            loading = loading,
            error = loadError,
            favorites = favorites.toSet(),
            back = back,
            select = ::select,
            onToggleFavorite = ::toggleFavorite,
            onInfo = { card -> if (acceptsInput()) { focus.clearFocus(); keyboard?.hide(); info = card } },
            overlay = infoDialog,
        )
    } else HukoriPage("选择${kind.label()}", back, fixedTitle = true, bottom = {
        Column(Modifier.fillMaxWidth()) {
            AppSearchBar(text, { if (acceptsInput()) text = it }, expanded, { if (acceptsInput()) expanded = it }, "搜索",
                onSearch = { if (acceptsInput()) appliedText = it }, onCancel = { if (acceptsInput()) appliedText = "" },
                modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 6.dp),
                inputModifier = Modifier.testTag("picker_search"), cancelModifier = Modifier.testTag("picker_search_cancel"),
                consumeBack = info == null)
            PickerCategories(categoryList, filter, ::selectFilter)
        }
    }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.navigationBars).only(WindowInsetsSides.Horizontal)).imePadding()) {
            val side = ((maxWidth - 800.dp) / 2).coerceAtLeast(12.dp)
            // Do not measure a restored LazyListState against a temporary empty list: that
            // would clamp its saved position before the catalog has finished loading.
            if (catalog == null) Column(Modifier.fillMaxWidth().padding(horizontal = side, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (loadError.isNotEmpty()) {
                    HintText(loadError, true)
                    TextButton("重试", { if (acceptsInput()) retry++ }, modifier = Modifier.testTag("picker_retry"))
                } else Box(Modifier.fillMaxWidth().height(48.dp)) { InfiniteProgressIndicator(size = 26.dp, strokeWidth = 2.4.dp) }
            } else LazyColumn(Modifier.fillMaxSize().testTag("capability_picker").scrollEndHaptic().overScrollVertical(), state = scroll, overscrollEffect = null,
                contentPadding = PaddingValues(start = side, end = side, top = 8.dp, bottom = 36.dp + com.hewei.hukori.ui.design.pageBottomInset),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (loading) item("reloading") {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        InfiniteProgressIndicator(size = 16.dp, strokeWidth = 2.dp)
                        Text("正在刷新能力目录…", style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
                    }
                }
                if (loadError.isNotEmpty()) item("load_error") {
                    FormBlocks {
                        HintText(loadError, true)
                        TextButton("重试", { if (acceptsInput()) retry++ }, modifier = Modifier.testTag("picker_retry"))
                    }
                }
                if (presentationNestingBlocked) item("nesting_cap_hint") {
                    HintText("当前已达弹窗 / 通知嵌套上限（最多 1 层子容器）。如需连续多步弹窗，请返回使用「绑定已有指令」。")
                }
                if (crossCategoryMatches > 0 && groups.isNotEmpty()) item("cross_category_matches") {
                    Button(
                        onClick = { selectFilter(PICKER_ALL) },
                        modifier = Modifier.fillMaxWidth().testTag("picker_view_all_matches"),
                    ) {
                        Text("在全部中查看 $crossCategoryMatches 个结果")
                    }
                }
                items(groups, key = { it.key }) { group ->
                    val isCollapsed = group.key in hiddenGroups
                    val motion = rememberHukoriDisclosureState(!isCollapsed, HukoriDisclosureScene.CatalogGroup)
                    Column {
                        PickerGroupHeader(group, motion) {
                            if (acceptsInput()) {
                                val next = if (isCollapsed) hiddenGroups - group.key else hiddenGroups + group.key
                                if (text.isNotEmpty()) searchCollapsed = next else setCollapsed(next)
                            }
                        }
                        HukoriReveal(motion) {
                            PickerFlow(
                                cards = group.cards,
                                enabled = !selecting && !loading && loadError.isEmpty(),
                                favorites = favorites.toSet(),
                                status = ::status,
                                blocked = ::nestingBlocked,
                                onSelect = ::select,
                                onToggleFavorite = ::toggleFavorite,
                                onInfo = { card -> if (acceptsInput()) { focus.clearFocus(); keyboard?.hide(); info = card } },
                            )
                        }
                    }
                }
                if (!loading && loadError.isEmpty() && groups.isEmpty()) item("empty") {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        EmptyState(
                            when {
                                filter == PICKER_FAVORITE && appliedText.isEmpty() -> "还没有常用${kind.label()}"
                                filter == PICKER_RECENT && appliedText.isEmpty() -> "还没有最近使用"
                                else -> "没有匹配的${kind.label()}"
                            },
                            when {
                                crossCategoryMatches > 0 -> "当前分类无结果，但全部分类中有 $crossCategoryMatches 个匹配项"
                                filter == PICKER_FAVORITE && appliedText.isEmpty() -> "长按任意能力卡片或在说明弹窗中可将其加入常用"
                                appliedText.isNotEmpty() -> "试试其他关键词，或切换到「全部」搜索"
                                else -> "选择过的条目会显示在「最近」中"
                            },
                        )
                        if (crossCategoryMatches > 0) {
                            Button(
                                onClick = { selectFilter(PICKER_ALL) },
                                modifier = Modifier.fillMaxWidth().testTag("picker_view_all_matches"),
                                colors = ButtonDefaults.buttonColorsPrimary(),
                            ) {
                                Text("在全部中查看 $crossCategoryMatches 个结果")
                            }
                        }
                    }
                }
            }
        }
        infoDialog()
    }
}

@Composable private fun PickerCategories(categories: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    val tabColors = GlassTabRowDefaults.primaryColors()
    val scrollState = rememberScrollState()
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(scrollState)
            .padding(horizontal = 12.dp)
            .padding(bottom = 8.dp)
            .selectableGroup()
            .testTag("picker_categories"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        categories.forEach { (key, title) ->
            val chosen = key == selected
            val background by animateColorAsState(
                if (chosen) tabColors.selectedContainerColor else MiuixTheme.colorScheme.surfaceContainerHigh,
                label = "categoryColor",
            )
            val foreground by animateColorAsState(
                if (chosen) tabColors.selectedContentColor else tabColors.contentColor,
                label = "categoryText",
            )
            val interactionSource = remember(key) { MutableInteractionSource() }
            val indication = remember(tabColors.pressedOverlayColor) {
                MiuixIndication(
                    color = tabColors.pressedOverlayColor.copy(alpha = 1f),
                    pressAlpha = tabColors.pressedOverlayColor.alpha,
                )
            }
            Box(
                Modifier
                    .testTag("picker_filter_$key")
                    .heightIn(min = 40.dp)
                    .widthIn(min = 60.dp)
                    .clip(CircleShape)
                    .background(background)
                    .selectable(
                        selected = chosen,
                        interactionSource = interactionSource,
                        indication = indication,
                        role = Role.Tab,
                        onClick = { onSelect(key) },
                    )
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = title,
                    style = if (chosen) MiuixTheme.textStyles.subtitle else MiuixTheme.textStyles.body2,
                    color = foreground,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable private fun PickerGroupHeader(group: PickerGroup, motion: HukoriDisclosureState, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag("picker_group_${group.key}").clip(RoundedCornerShape(16.dp))
        .clickable(role = Role.Button, onClick = toggle).semantics { heading(); stateDescription = if (motion.expanded) "已展开" else "已折叠" }
        .heightIn(min = 48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(group.title, style = MiuixTheme.textStyles.subtitle, modifier = Modifier.weight(1f))
        Text(group.cards.size.toString(), style = MiuixTheme.textStyles.footnote1, color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
        Icon(AppSymbols.ExpandMore, null, Modifier.padding(start = 8.dp).size(20.dp).testTag("picker_group_chevron_${group.key}").graphicsLayer { rotationZ = -90f * (1f - motion.progress) },
            tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable private fun PickerFlow(
    cards: List<CapabilityCard>,
    enabled: Boolean,
    favorites: Set<String> = emptySet(),
    status: (CapabilityCard) -> SystemEventAvailability.Warning?,
    blocked: (CapabilityCard) -> Boolean = { false },
    onSelect: (CapabilityCard) -> Unit,
    onToggleFavorite: (CapabilityCard) -> Unit = {},
    onInfo: (CapabilityCard) -> Unit,
) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val textStyle = MiuixTheme.textStyles.body2
    val statusStyle = MiuixTheme.textStyles.footnote2
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = maxWidth
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            cards.forEach { card ->
                key(card.id) {
                    val warning = status(card)
                    val isBlocked = blocked(card)
                    val isFavorite = card.id in favorites
                    val hasInfo = isBlocked || warning != null || pickerDescription(card) != null
                    val statusLabel = if (isBlocked) "已达嵌套上限" else warning?.badge
                    // Measure natural text width before FlowRow sees the remaining space. Otherwise
                    // a long label can be squeezed into the end of a row instead of wrapping its tile.
                    val textWidth = remember(card.name, statusLabel, textStyle, statusStyle, density) {
                        maxOf(measurer.measure(card.name, textStyle, softWrap = false).size.width,
                            statusLabel?.let { measurer.measure(it, statusStyle, softWrap = false).size.width } ?: 0)
                    }
                    val favExtra = if (isFavorite) 16.dp else 0.dp
                    val width = with(density) {
                        (textWidth + 18.dp.roundToPx() + 4.dp.roundToPx() + 8.dp.roundToPx() + favExtra.roundToPx() +
                            (if(hasInfo)44.dp else 8.dp).roundToPx()).toDp()
                    }.coerceAtLeast(72.dp).coerceAtMost(available)
                    val interaction=remember(card.id) { MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    val infoInteraction = remember(card.id) { MutableInteractionSource() }
                    val infoPressed by infoInteraction.collectIsPressedAsState()
                    Row(Modifier.width(width).testTag("picker_select_${card.id}").clip(RoundedCornerShape(16.dp))
                        .graphicsLayer { alpha = if (isBlocked) 0.56f else 1f }
                        .background(if(pressed && !isBlocked)MiuixTheme.colorScheme.secondaryVariant else MiuixTheme.colorScheme.surfaceContainer)
                        .combinedClickable(
                            enabled = enabled,
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Button,
                            onClick = { onSelect(card) },
                            onLongClick = { onToggleFavorite(card) },
                        ), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).testTag("picker_tile_${card.id}")
                            .heightIn(min = 48.dp).padding(start = 8.dp, end = if (hasInfo) 0.dp else 8.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            RuleIconGlyph(card.icon, tint = ruleColor(card.color), modifier = Modifier.testTag("picker_icon_${card.id}"), size = 18.dp)
                            Spacer(Modifier.width(4.dp))
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                    Text(card.name, modifier=Modifier.testTag("picker_label_${card.id}"), style = textStyle, color = MiuixTheme.colorScheme.onSurfaceContainer)
                                    if (isFavorite) {
                                        Icon(AppSymbols.FavoritesFill, "已收藏", Modifier.size(12.dp), tint = MiuixTheme.colorScheme.primary)
                                    }
                                }
                                if (statusLabel != null) Text(statusLabel, style = statusStyle, color = MiuixTheme.colorScheme.error)
                            }
                        }
                        if (hasInfo) Box(
                            modifier = Modifier
                                .width(44.dp)
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (infoPressed) MiuixTheme.colorScheme.secondaryVariant else androidx.compose.ui.graphics.Color.Transparent)
                                .testTag("picker_info_${card.id}")
                                .clickable(enabled = enabled, interactionSource = infoInteraction, indication = null, role = Role.Button, onClick = { onInfo(card) }),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(AppSymbols.Info, "${card.name}的说明${warning?.let { "，${it.detail}" }.orEmpty()}", Modifier.size(18.dp),
                                tint = if (!isBlocked && warning == null) MiuixTheme.colorScheme.onSurfaceVariantActions else MiuixTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
    }
}

internal fun variablePickerScope(provider: String): String = when {
    provider.startsWith("variable.global.") || provider.startsWith("dictionary.global.") -> "global"
    provider.startsWith("variable.command.") || provider.startsWith("dictionary.command.") -> "command"
    else -> ""
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun VariableOperationsPage(
    scope: String,
    cards: List<CapabilityCard>,
    loading: Boolean,
    error: String,
    favorites: Set<String>,
    back: () -> Unit,
    select: (CapabilityCard) -> Unit,
    onToggleFavorite: (CapabilityCard) -> Unit,
    onInfo: (CapabilityCard) -> Unit,
    overlay: @Composable () -> Unit = {},
) {
    var query by rememberSaveable(scope) { mutableStateOf("") }
    var searchExpanded by remember { mutableStateOf(false) }
    val filtered = remember(cards, query) {
        val tokens = pickerSearchTokens(query)
        if (tokens.isEmpty()) cards else cards.filter { card ->
            val hay = pickerSearchFold(listOf(card.name, card.description, card.provider, card.keywords.joinToString(" ")).joinToString(" "))
            tokens.all { hay.contains(it) }
        }
    }
    HukoriPage(if(scope=="global")"全局变量" else "指令参数",back,fixedTitle=true, bottom = {
        AppSearchBar(
            query = query,
            onQueryChange = { query = it },
            expanded = searchExpanded,
            onExpandedChange = { searchExpanded = it },
            label = "搜索操作",
            onSearch = {},
            onCancel = { query = ""; searchExpanded = false },
            modifier = Modifier.padding(horizontal = 12.dp).padding(bottom = 8.dp),
        )
    }) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).padding(horizontal=12.dp)) {
            val columns=((maxWidth.value+12f)/(176f*LocalDensity.current.fontScale+12f)).toInt().coerceIn(1,3)
            LazyVerticalGrid(columns=GridCells.Fixed(columns),modifier=Modifier.fillMaxSize().testTag("variable_operations"),
                horizontalArrangement=Arrangement.spacedBy(12.dp),verticalArrangement=Arrangement.spacedBy(12.dp),
                contentPadding=PaddingValues(top=12.dp,bottom=pageBottomInset+24.dp)) {
                if(error.isNotEmpty())item(span={GridItemSpan(maxLineSpan)}){HintText(error,true)}
                for(dictionary in listOf(false,true)) {
                    val group=filtered.filter { it.provider.startsWith("dictionary.")==dictionary }
                    if(group.isNotEmpty())item(span={GridItemSpan(maxLineSpan)}) { SectionTitle(if(dictionary)"字典操作" else "变量操作") }
                    items(group,key={it.id}) { card ->
                        val hasInfo = pickerDescription(card) != null
                        val isFavorite = card.id in favorites
                        Card(Modifier.fillMaxWidth()) {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 72.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    Modifier.weight(1f).testTag("picker_select_${card.id}")
                                        .combinedClickable(
                                            enabled = !loading,
                                            role = Role.Button,
                                            onClick = { select(card) },
                                            onLongClick = { onToggleFavorite(card) },
                                        )
                                        .padding(start = 16.dp, end = if (hasInfo) 4.dp else 16.dp, top = 16.dp, bottom = 16.dp),
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RuleIconGlyph(card.icon, tint = MiuixTheme.colorScheme.onSurfaceContainer, size = 26.dp)
                                    Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(card.name, Modifier.weight(1f, fill = false), style = MiuixTheme.textStyles.main)
                                        if (isFavorite) {
                                            Icon(AppSymbols.FavoritesFill, "已收藏", Modifier.size(14.dp), tint = MiuixTheme.colorScheme.primary)
                                        }
                                    }
                                }
                                if (hasInfo) {
                                    IconButton(
                                        onClick = { onInfo(card) },
                                        enabled = !loading,
                                        modifier = Modifier.padding(end = 4.dp).testTag("picker_info_${card.id}"),
                                    ) {
                                        Icon(AppSymbols.Info, "${card.name}的说明", Modifier.size(20.dp), tint = MiuixTheme.colorScheme.onSurfaceVariantActions)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if(loading && cards.isEmpty())InfiniteProgressIndicator(Modifier.align(Alignment.Center), size = 26.dp, strokeWidth = 2.4.dp)
        }
        overlay()
    }
}
