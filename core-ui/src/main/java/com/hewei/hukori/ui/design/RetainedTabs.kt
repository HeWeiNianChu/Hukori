package com.hewei.hukori.ui.design

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.pager.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.hewei.hukori.model.MainPagerGesture
import top.yukonga.miuix.kmp.utils.*

/** The platform pager owns page composition/measurement; saved state outlives its lazy pages. */
@Composable
fun HukoriRetainedTabs(state: HukoriMainPagerState, retainedIndex: Int, retentionKey: Any?,
    modifier: Modifier = Modifier, capture: Modifier = Modifier, userSwipeEnabled: Boolean = true,
    presented: Boolean = true, tagPrefix: String = "main", prepareAdjacent: Boolean = true,
    content: @Composable BoxScope.(Int) -> Unit) {
    val pager = state.pager
    val pages = rememberSaveableStateHolder()
    val mode = if (LocalAppearance.current.pagerGesture == MainPagerGesture.CROSS_AXIS)
        PagerInterceptionMode.CrossAxis else PagerInterceptionMode.Native
    val enabled = userSwipeEnabled && presented
    LaunchedEffect(pager) {
        pager.interactionSource.interactions.collect { interaction ->
            if (interaction is DragInteraction.Start) state.takeOverTouch()
        }
    }
    val fling = PagerDefaults.flingBehavior(pager, snapAnimationSpec = PagerNavigationSpringSpec)
    Box(modifier.clipToBounds().then(capture)) {
        HorizontalPager(state = pager,
            modifier = Modifier.fillMaxSize().testTag("${tagPrefix}_pager")
                .pagerGestureOverride(pager, fling, mode, enabled, onTriggered = { state.takeOverTouch() }),
            key = { it }, beyondViewportPageCount = if (prepareAdjacent) 1 else 0,
            userScrollEnabled = enabled && mode == PagerInterceptionMode.Native,
            pageNestedScrollConnection = if (mode == PagerInterceptionMode.CrossAxis) PagerGestureNestedScrollConnection
                else PagerDefaults.pageNestedScrollConnection(pager, Orientation.Horizontal),
            flingBehavior = fling, overscrollEffect = null,
        ) { index ->
            key(index, if (index == retainedIndex) retentionKey else Unit) {
                pages.SaveableStateProvider(index) {
                    val active = presented && state.presentedPage == index
                    CompositionLocalProvider(LocalHukoriContentActive provides active) {
                        Box(Modifier.fillMaxSize().then(if (active) Modifier.testTag("${tagPrefix}_page_$index") else
                            Modifier.clearAndSetSemantics { }.focusProperties { canFocus = false })) { content(index) }
                    }
                }
            }
        }
    }
}
