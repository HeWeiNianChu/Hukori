package com.hewei.hukori.ui

// Shared application picker UI components aligned with Mishka AppProxyScreen.kt:
// - 40dp squircle AppIcon with async LRU/GPU cache
// - Card + BasicComponent + trailing Checkbox / RadioButton
// - Top-bar GlassIconDropdownMenu for select all / deselect all / invert / system apps / clipboard import-export
// - SmallTitle count header computed from the visible list while preserving hidden system app selections
// - PullToRefresh wrapper

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected as semanticsSelected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hewei.hukori.data.ApplicationCatalogEntry
import com.hewei.hukori.model.ApplicationSetCapabilities
import com.hewei.hukori.ui.design.AppSymbols
import com.hewei.hukori.ui.design.HukoriIconDropdownMenu
import com.hewei.hukori.ui.design.LocalAppearance
import com.hewei.hukori.ui.design.LocalInTopAppBarBottomContent
import com.hewei.hukori.ui.design.LocalTopBarContentScrolled
import com.hewei.hukori.ui.design.glassBackdrop
import com.hewei.hukori.ui.design.glassEffectsActive
import com.hewei.hukori.ui.design.glassStroke
import com.hewei.hukori.ui.design.hukoriMainPagerGestureOwner
import com.hewei.hukori.ui.design.hukoriMenuItem
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Checkbox
import top.yukonga.miuix.kmp.basic.DropdownEntry
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.RadioButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.TabRowDefaults
import top.yukonga.miuix.kmp.basic.TabRowWithContour
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassScrollableTabRow
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRowDefaults
import top.yukonga.miuix.kmp.glass.GlassTabRowDefaults
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val ApplicationRefreshTexts = listOf("下拉刷新", "松开刷新", "正在刷新", "刷新完成")

@Composable
internal fun ApplicationSelectCardRow(
    appName: String,
    packageName: String,
    selected: Boolean,
    multi: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    summary: String = packageName,
    missing: Boolean = false,
) {
    val surfaceColor = MiuixTheme.colorScheme.surfaceContainer
    val titleColor = MiuixTheme.colorScheme.onSurface
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val headlineSize = MiuixTheme.textStyles.headline1.fontSize
    val summarySize = MiuixTheme.textStyles.body2.fontSize

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .squircleSurface(surfaceColor, CardDefaults.CornerRadius)
            .heightIn(min = 56.dp)
            .semantics {
                if (multi) toggleableState = ToggleableState(selected) else semanticsSelected = selected
            }
            .clickable(
                role = if (multi) Role.Checkbox else Role.RadioButton,
                onClick = {
                    onToggle(if (multi) !selected else true)
                },
            )
            .padding(BasicComponentDefaults.InsideMargin),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(
            packageName = packageName,
            size = 40.dp,
            missing = missing,
        )
        Spacer(Modifier.width(18.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = appName,
                fontSize = headlineSize,
                fontWeight = FontWeight.Medium,
                color = titleColor,
            )
            Text(
                text = summary,
                fontSize = summarySize,
                color = summaryColor,
            )
        }
        Spacer(Modifier.width(8.dp))
        if (multi) {
            Checkbox(
                state = ToggleableState(selected),
                onClick = null,
            )
        } else {
            RadioButton(
                selected = selected,
                onClick = null,
            )
        }
    }
}

@Composable
internal fun ApplicationListCountHeader(
    selectedCount: Int,
    totalCount: Int,
    modifier: Modifier = Modifier,
    hiddenSystemSelectedCount: Int = 0,
) {
    val systemNote = if (hiddenSystemSelectedCount > 0) "，另含 $hiddenSystemSelectedCount 个已选系统应用" else ""
    SmallTitle(
        text = "应用列表（已选 $selectedCount / 共 $totalCount$systemNote）",
        modifier = modifier,
    )
}

/** Distinct semantic icon for each built-in application set. */
internal fun builtinApplicationSetIcon(id: String): ImageVector = when (id) {
    ApplicationSetCapabilities.ALL -> AppSymbols.Apps
    ApplicationSetCapabilities.SYSTEM -> AppSymbols.AppSettings
    ApplicationSetCapabilities.USER -> AppSymbols.HomeScreen
    ApplicationSetCapabilities.XPOSED -> AppSymbols.Processor
    else -> AppSymbols.FolderFill
}

/**
 * Shared Glass / Ordinary segmented tab row.
 *
 * Defaults to Miuix's native track height ([GlassSegmentedTabRowDefaults.Height]) and typography
 * so general callers (such as the global clipboard) keep standard proportions unless a screen
 * explicitly opts into a taller picker bar ([height] / [enlargedLabels]).
 *
 * Floating Glass material, bloom stroke and shadow only activate while content is actively
 * scrolling beneath a pinned top-bar slot (`surfaceAlpha = 0f` at rest or outside top-bar chrome),
 * matching Miuix's official IconPage / GlassPage and TopBarIconButton behavior.
 */
@Composable
internal fun HukoriSegmentedTabRow(
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    tagPrefix: String = "segmented_tab",
    height: Dp = GlassSegmentedTabRowDefaults.Height,
    enlargedLabels: Boolean = false,
    contentScrolled: Boolean? = null,
) {
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val baseTextStyles = MiuixTheme.textStyles
    val tabTextStyles = remember(baseTextStyles, enlargedLabels) {
        if (enlargedLabels) {
            baseTextStyles.copy(
                body2 = baseTextStyles.body2.copy(fontSize = 15.5.sp),
                subtitle = baseTextStyles.subtitle.copy(fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold),
            )
        } else {
            baseTextStyles
        }
    }
    val body = tabTextStyles.body2
    val selectedText = tabTextStyles.subtitle
    val labelSize = remember(labels, body, selectedText, measurer, density) {
        val sizes = labels.flatMap { label ->
            listOf(body, selectedText).map { style ->
                measurer.measure(label, style = style, maxLines = 1, softWrap = false).size
            }
        }
        IntSize(sizes.maxOf { it.width }, sizes.maxOf { it.height })
    }
    val widestLabel = with(density) { labelSize.width.toDp() }
    val segmentedHeight = height
    val scrollableHeight = maxOf(
        segmentedHeight,
        GlassTabRowDefaults.Height,
        with(density) { (labelSize.height + 2 * GlassTabRowDefaults.TabPaddingVertical.roundToPx()).toDp() },
    )
    val requiredWidth = (widestLabel + GlassSegmentedTabRowDefaults.TabPaddingHorizontal * 2) * labels.size +
        GlassSegmentedTabRowDefaults.TrackPadding * 2 + GlassSegmentedTabRowDefaults.TabGap * (labels.size - 1)
    val tabList = rememberLazyListState()
    val inTopBar = LocalInTopAppBarBottomContent.current
    val isScrolled = contentScrolled ?: if (inTopBar) LocalTopBarContentScrolled.current else false
    val effectsActive = glassEffectsActive()
    val tabSurfaceAlpha = if (inTopBar && isScrolled && effectsActive) 1f else 0f
    val tabShadow = if (Build.VERSION.SDK_INT >= 33) {
        GlassShadows.Float
    } else {
        GlassShadows.Float.takeIf { inTopBar && isScrolled }
    }
    val tabContent: @Composable () -> Unit = {
        BoxWithConstraints(modifier.fillMaxWidth().testTag(tagPrefix).hukoriMainPagerGestureOwner()) {
            val fitsSegments = maxWidth >= requiredWidth
            if (LocalAppearance.current.usesGlass) {
                if (inTopBar) {
                    val headerBackdrop = glassBackdrop()
                    val fallbackBackdrop = rememberLayerBackdrop()
                    if (fitsSegments) {
                        GlassSegmentedTabRow(
                            tabs = labels,
                            selectedIndex = selected,
                            onSelect = onSelect,
                            backdrop = headerBackdrop ?: fallbackBackdrop,
                            height = segmentedHeight,
                            surfaceAlpha = tabSurfaceAlpha,
                            stroke = glassStroke(GlassSegmentedTabRowDefaults.stroke()),
                            shadow = tabShadow,
                            modifier = Modifier.fillMaxWidth().testTag("${tagPrefix}_glass"),
                        )
                    } else {
                        GlassScrollableTabRow(
                            tabs = labels,
                            selectedIndex = selected,
                            onSelect = onSelect,
                            height = scrollableHeight,
                            backdrop = headerBackdrop,
                            surfaceAlpha = tabSurfaceAlpha,
                            stroke = glassStroke(GlassTabRowDefaults.stroke()),
                            shadow = tabShadow,
                            modifier = Modifier.fillMaxWidth().testTag("${tagPrefix}_glass_scrollable"),
                        )
                    }
                } else {
                    // Outside AdaptiveTopAppBar, capture only an opaque sibling so the row never
                    // forms a RenderNode cycle and always stays in its clean resting state.
                    val source = rememberLayerBackdrop()
                    Box(Modifier.fillMaxWidth()) {
                        Box(Modifier.matchParentSize().layerBackdrop(source).background(MiuixTheme.colorScheme.surface))
                        if (fitsSegments) {
                            GlassSegmentedTabRow(
                                tabs = labels,
                                selectedIndex = selected,
                                onSelect = onSelect,
                                backdrop = source,
                                height = segmentedHeight,
                                surfaceAlpha = 0f,
                                stroke = glassStroke(GlassSegmentedTabRowDefaults.stroke()),
                                shadow = tabShadow,
                                modifier = Modifier.fillMaxWidth().testTag("${tagPrefix}_glass"),
                            )
                        } else {
                            GlassScrollableTabRow(
                                tabs = labels,
                                selectedIndex = selected,
                                onSelect = onSelect,
                                height = scrollableHeight,
                                backdrop = source.takeIf { effectsActive },
                                surfaceAlpha = 0f,
                                stroke = glassStroke(GlassTabRowDefaults.stroke()),
                                shadow = tabShadow,
                                modifier = Modifier.fillMaxWidth().testTag("${tagPrefix}_glass_scrollable"),
                            )
                        }
                    }
                }
            } else {
                val minimum = maxOf(TabRowDefaults.TabRowWithContourMinWidth, widestLabel + 16.dp)
                val contourHeight = maxOf(TabRowDefaults.TabRowWithContourHeight, segmentedHeight)
                TabRowWithContour(
                    tabs = labels,
                    selectedTabIndex = selected,
                    onTabSelected = onSelect,
                    minWidth = minimum,
                    maxWidth = maxOf(minimum, TabRowDefaults.TabRowWithContourMaxWidth),
                    height = contourHeight,
                    listState = tabList,
                    modifier = Modifier.fillMaxWidth().testTag("${tagPrefix}_contour"),
                )
            }
        }
    }
    if (enlargedLabels) {
        MiuixTheme(colors = MiuixTheme.colorScheme, textStyles = tabTextStyles, content = tabContent)
    } else {
        tabContent()
    }
}

/**
 * Entries from InstalledApplicationCatalog are already pre-sorted in case-insensitive label order.
 * Keep list positions stable when toggling selections so rows never jump around; use
 * [showSelectedOnly] when the user explicitly filters to selected apps.
 */
internal fun filterAndSortApplications(
    entries: List<ApplicationCatalogEntry>,
    showSystemApps: Boolean,
    hasSelection: Boolean = true,
    showSelectedOnly: Boolean = false,
    isSelected: (ApplicationCatalogEntry) -> Boolean,
): List<ApplicationCatalogEntry> {
    if (entries.isEmpty()) return emptyList()
    if (showSystemApps && !showSelectedOnly) return entries
    val out = ArrayList<ApplicationCatalogEntry>(entries.size)
    for (entry in entries) {
        val selected = hasSelection && isSelected(entry)
        if (showSelectedOnly) {
            if (!selected) continue
        } else {
            if (!showSystemApps && entry.application.isSystem) continue
        }
        out.add(entry)
    }
    return out
}

@Composable
internal fun ApplicationFilterMenu(
    showSystemApps: Boolean,
    onToggleSystemApps: (Boolean) -> Unit,
    enabled: Boolean = true,
    showSelectedOnly: Boolean = false,
    onToggleSelectedOnly: ((Boolean) -> Unit)? = null,
    onSelectAll: (() -> Unit)? = null,
    onDeselectAll: (() -> Unit)? = null,
    onInvertSelection: (() -> Unit)? = null,
    onManualInput: (() -> Unit)? = null,
    onImportPackages: ((String) -> Unit)? = null,
    onExportPackages: (() -> String)? = null,
    onNotice: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val entries = remember(
        showSystemApps,
        showSelectedOnly,
        onToggleSelectedOnly,
        onSelectAll,
        onDeselectAll,
        onInvertSelection,
        onManualInput,
        onImportPackages,
        onExportPackages,
    ) {
        buildList {
            val batchItems = buildList {
                onSelectAll?.let { add(DropdownItem("全选", onClick = it)) }
                onDeselectAll?.let { add(DropdownItem("取消全选", onClick = it)) }
                onInvertSelection?.let { add(DropdownItem("反选", onClick = it)) }
            }
            if (batchItems.isNotEmpty()) add(DropdownEntry(batchItems))
            add(
                DropdownEntry(
                    buildList {
                        onToggleSelectedOnly?.let { toggleSelected ->
                            add(
                                DropdownItem(
                                    text = "仅显示已选中",
                                    selected = showSelectedOnly,
                                    onClick = { toggleSelected(!showSelectedOnly) },
                                ),
                            )
                        }
                        add(
                            DropdownItem(
                                text = if (showSystemApps) "隐藏系统应用" else "显示系统应用",
                                selected = showSystemApps,
                                onClick = { onToggleSystemApps(!showSystemApps) },
                            ),
                        )
                    },
                ),
            )
            val clipboardItems = buildList {
                onManualInput?.let { manualAction ->
                    add(DropdownItem("手动输入包名", onClick = manualAction))
                }
                onImportPackages?.let { importAction ->
                    add(
                        DropdownItem("从剪贴板导入", onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val text = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            if (text.isNotBlank()) importAction(text) else onNotice?.invoke("剪贴板为空")
                        }),
                    )
                }
                onExportPackages?.let { exportAction ->
                    add(
                        DropdownItem("导出到剪贴板", onClick = {
                            val exported = exportAction()
                            if (exported.isNotBlank()) {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("application_packages", exported))
                                onNotice?.invoke("已复制包名列表")
                            } else {
                                onNotice?.invoke("当前未选择应用")
                            }
                        }),
                    )
                }
            }
            if (clipboardItems.isNotEmpty()) add(DropdownEntry(clipboardItems))
        }
    }
    HukoriIconDropdownMenu(
        entries = entries,
        enabled = enabled,
        topBarButton = true,
        modifier = Modifier.testTag("application_picker_more"),
    ) {
        Icon(
            imageVector = AppSymbols.More,
            contentDescription = "更多选项",
            tint = MiuixTheme.colorScheme.onSurface,
            modifier = Modifier.size(28.dp),
        )
    }
}

@Composable
internal fun ApplicationRefreshContainer(
    isRefreshing: Boolean,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
    topPadding: Dp = 0.dp,
    content: @Composable () -> Unit,
) {
    PullToRefresh(
        isRefreshing = isRefreshing,
        onRefresh = onRefresh,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = topPadding + 6.dp),
        refreshTexts = ApplicationRefreshTexts,
        content = content,
    )
}

internal suspend fun refreshApplicationCatalog(vm: HukoriViewModel, modules: Boolean = false) {
    vm.repo.prepareApplicationCatalog(modules)
    try {
        kotlinx.coroutines.withTimeoutOrNull(4_000L) {
            vm.repo.installedApplications()
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Throwable) {
    }
}
