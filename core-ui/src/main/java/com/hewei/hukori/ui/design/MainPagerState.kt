package com.hewei.hukori.ui.design

import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.MotionDurationScale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.utils.springAnimateToPage

/** One owner for the requested tab, the displayed page and interruptible page movement. */
@Stable
class HukoriMainPagerState internal constructor(val pager: PagerState, private val scope: CoroutineScope) {
    private var navigation: Job? = null
    private var generation = 0
    var requestedPage by mutableStateOf<Int?>(null)
        private set

    val selectedIndex: Int get() = requestedPage ?: pager.currentPage
    private val presented = derivedStateOf {
        if (requestedPage == null && !pager.isScrollInProgress && pager.currentPageOffsetFraction == 0f) pager.currentPage else -1
    }
    /** A touch without horizontal movement must not disable the page's buttons or vertical list. */
    val presentedPage: Int get() = presented.value

    fun selectPage(index: Int, animate: Boolean = true) {
        if (index !in 0 until pager.pageCount || index == selectedIndex &&
            (requestedPage != null || pager.currentPageOffsetFraction == 0f)) return
        val request = ++generation
        navigation?.cancel()
        requestedPage = index
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // PagerState.scroll awaits its first layout; no additional display frame is needed.
                if (animate && (scope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) > 0f) {
                    pager.springAnimateToPage(index)
                } else pager.scrollToPage(index)
            } finally {
                // A cancelled animation must never clear a newer request or reselect its old page.
                if (generation == request) {
                    requestedPage = null
                    navigation = null
                }
            }
        }
        navigation = job
        job.start()
    }

    internal fun takeOverTouch() {
        generation++
        navigation?.cancel()
        navigation = null
        requestedPage = null
    }

}

@Composable
fun rememberHukoriMainPagerState(pageCount: Int, initialPage: Int = 0): HukoriMainPagerState {
    require(pageCount > 0)
    var savedSelection by rememberSaveable { mutableIntStateOf(initialPage.coerceIn(0, pageCount - 1)) }
    val pager = rememberPagerState(initialPage = savedSelection, pageCount = { pageCount })
    val scope = rememberCoroutineScope()
    val state = remember(pager, scope) { HukoriMainPagerState(pager, scope) }
    val restorePage = remember(state) { savedSelection.coerceIn(0, pageCount - 1) }
    LaunchedEffect(state) {
        if (pager.currentPage != restorePage || pager.currentPageOffsetFraction != 0f) state.selectPage(restorePage, false)
        snapshotFlow { state.selectedIndex }.collect { savedSelection = it }
    }
    return state
}
