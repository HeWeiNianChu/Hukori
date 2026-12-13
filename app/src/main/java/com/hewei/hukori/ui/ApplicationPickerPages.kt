package com.hewei.hukori.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.gestures.TargetedFlingBehavior
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.snapFlingBehavior
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** SearchPage retains two layouts during its transition. Each needs its own PagerState,
 * while page intent and selection belong to this single coordinator. */
@Stable
internal class ApplicationPickerPages(
    val ordinary: PagerState,
    val search: PagerState,
    private val scope: CoroutineScope,
    initialPage: Int,
) {
    var selectedIndex by mutableIntStateOf(initialPage)
        private set
    private var searching by mutableStateOf(false)
    private var navigation: Job? = null
    private var generation = 0
    internal val current: PagerState get() = if (searching) search else ordinary
    private val hidden: PagerState get() = if (searching) ordinary else search

    fun layout(searching: Boolean): PagerState = if (searching) search else ordinary

    fun searchVisibility(visible: Boolean) {
        if (searching == visible) return
        // Settle both surfaces before their visibility changes. No layout state is
        // borrowed by the other surface, including during the search fade-out.
        val selected = if (navigation != null) selectedIndex else current.currentPage
        cancelNavigation()
        searching = visible
        selectedIndex = selected
        ordinary.requestScrollToPage(selected)
        search.requestScrollToPage(selected)
    }

    fun selectPage(page: Int) {
        if (page !in 0 until ordinary.pageCount) return
        cancelNavigation()
        val token = generation
        selectedIndex = page
        hidden.requestScrollToPage(page)
        val pager = current
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try { pager.animateScrollToPage(page) }
            finally {
                if (generation == token) {
                    navigation = null
                    synchronizeSelection()
                }
            }
        }
        navigation = job
        job.start()
    }

    fun cancelNavigation() {
        generation++
        navigation?.cancel()
        navigation = null
    }

    internal fun synchronizeSelection() {
        if (navigation != null) return
        selectedIndex = current.currentPage
        if (hidden.currentPage != selectedIndex || hidden.currentPageOffsetFraction != 0f) {
            hidden.requestScrollToPage(selectedIndex)
        }
    }
}

@Composable internal fun rememberApplicationPickerPages(): ApplicationPickerPages {
    var savedPage by rememberSaveable { mutableIntStateOf(0) }
    val ordinary = rememberPagerState(initialPage = savedPage, pageCount = { 2 })
    val search = rememberPagerState(initialPage = savedPage, pageCount = { 2 })
    val scope = rememberCoroutineScope()
    val pages = remember(ordinary, search, scope) { ApplicationPickerPages(ordinary, search, scope, savedPage) }
    LaunchedEffect(pages) {
        snapshotFlow { Triple(pages.current, pages.current.currentPage, pages.current.isScrollInProgress) }
            .collect { pages.synchronizeSelection() }
    }
    LaunchedEffect(pages) { snapshotFlow { pages.selectedIndex }.collect { savedPage = it } }
    return pages
}

/** These pickers have exactly two full-width, start-aligned pages without page spacing.
 * Compose 1.12.1's default pager direction detector retains a cancelled DOWN because
 * its changedToUp() excludes consumed cancellation events. Snap from actual layout
 * geometry instead, without writing private state or remounting either page/draft.
 * See application-sets-recovery-20261123.md, r74, for source and device evidence. */
@Composable internal fun rememberApplicationPickerFlingBehavior(state: PagerState): TargetedFlingBehavior {
    val decay = rememberSplineBasedDecay<Float>()
    val minimumVelocity = with(LocalDensity.current) { 400.dp.toPx() }
    return remember(state, decay, minimumVelocity) {
        snapFlingBehavior(
            snapLayoutInfoProvider = object : SnapLayoutInfoProvider {
                // At most one page remains in a two-page picker; use the stock snap spring.
                override fun calculateApproachOffset(velocity: Float, decayOffset: Float) = 0f
                override fun calculateSnapOffset(velocity: Float): Float = applicationPickerSnapOffset(
                    state.layoutInfo.visiblePagesInfo.map { it.offset }, velocity, minimumVelocity,
                )
            },
            decayAnimationSpec = decay,
            snapAnimationSpec = spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 1f),
        )
    }
}

/** Offsets are logical scroll distances supplied by PagerLayoutInfo, including in RTL.
 * Slow drags choose the nearest actual page; flings choose the bound in their direction.
 * No position from an earlier pointer sequence participates in this decision. */
internal fun applicationPickerSnapOffset(offsets: List<Int>, velocity: Float, minimumVelocity: Float): Float {
    val closest = offsets.minByOrNull { abs(it) } ?: return 0f
    val target = when {
        abs(velocity) < minimumVelocity -> closest
        velocity > 0f -> offsets.filter { it >= 0 }.minOrNull() ?: closest
        else -> offsets.filter { it <= 0 }.maxOrNull() ?: closest
    }
    return target.toFloat()
}
