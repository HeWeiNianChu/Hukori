package com.hewei.hukori.ui.design

import androidx.compose.animation.*
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.anim.folmeSpring
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** A directory's forward/back transition; outgoing rows never retain input targets. */
@Composable
fun <T> HukoriDirectorySwap(value: T, backwards: Boolean, modifier: Modifier = Modifier,
    content: @Composable (T) -> Unit) {
    val transition = updateTransition(value, label = "directory")
    transition.AnimatedContent(modifier.clipToBounds(), transitionSpec = {
        val direction = if (backwards) -1 else 1
        (slideInHorizontally(tween(300, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { it * direction } +
            fadeIn(tween(180)) togetherWith
            slideOutHorizontally(tween(300, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { -it * direction / 3 } +
            fadeOut(tween(140))).using(null)
    }) { shown ->
        Box(Modifier.graphicsLayer().then(if (shown == value) Modifier else Modifier.clearAndSetSemantics { }
            .focusProperties { canFocus = false }.pointerInput(Unit) {
                awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
            })) { CompositionLocalProvider(LocalHukoriContentActive provides (LocalHukoriContentActive.current && shown==value)) { content(shown) } }
    }
}

/** Match HC's gentle data-capsule resize without animating a whole row or table. */
fun Modifier.hcPillAnimatedSize(alignment: Alignment = Alignment.CenterStart): Modifier = animateContentSize(
    animationSpec = tween(280, easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)),
    alignment = alignment,
)

// Activity changes invalidate readers without recomposing unrelated page content.
val LocalHukoriContentActive = compositionLocalOf { true }

/** The purpose is mandatory: help, fields and sections do not share a visual treatment. */
@Composable
fun HukoriReveal(visible: Boolean, scene: HukoriDisclosureScene, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    HukoriReveal(rememberHukoriDisclosureState(visible, scene), modifier, content)
}

/** Heavy virtualized surfaces use one layout tree; animation reads stay in the draw layer. */
@Composable
fun <T> HukoriSurfaceSwap(
    value: T,
    modifier: Modifier = Modifier,
    contentKey: (T) -> Any?,
    travel: Dp = 8.dp,
    content: @Composable BoxScope.(T) -> Unit,
) {
    var shown by remember { mutableStateOf(value) }
    var shownKey by remember { mutableStateOf(contentKey(value)) }
    val targetKey = contentKey(value)
    val latest by rememberUpdatedState(value)
    val alpha = remember { Animatable(1f) }
    val translation = remember { Animatable(0f) }
    val offset = with(LocalDensity.current) { travel.toPx() }
    SideEffect { if (shownKey == targetKey) shown = value }
    LaunchedEffect(targetKey) {
        if (shownKey != targetKey) {
            alpha.animateTo(0f, tween(80))
            shown = latest
            shownKey = contentKey(latest)
            translation.snapTo(offset)
        }
        coroutineScope {
            launch { alpha.animateTo(1f, tween(160)) }
            launch { translation.animateTo(0f, folmeSpring(damping = 1f, response = 0.30f)) }
        }
    }
    Box(modifier.graphicsLayer {
        this.alpha = alpha.value
        translationY = translation.value
    }.then(if (shownKey == targetKey) Modifier else Modifier
        .clearAndSetSemantics { }
        .focusProperties { canFocus = false }
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
            }
        })) {
        // Same-surface data updates render directly. The retained snapshot is
        // read only while departing, avoiding a second composition per refresh.
        CompositionLocalProvider(LocalHukoriContentActive provides (LocalHukoriContentActive.current && shownKey == targetKey)) {
            key(shownKey) { content(if (shownKey == targetKey) value else shown) }
        }
    }
}

/** Current and incoming content only; exiting layers never own input or accessibility. */
@Composable
fun <T> HukoriContentSwap(
    value: T,
    modifier: Modifier = Modifier,
    contentKey: (T) -> Any? = { it },
    travel: Dp = 0.dp,
    alignment: Alignment = Alignment.TopStart,
    content: @Composable BoxScope.(T) -> Unit,
) {
    val transition = updateTransition(value, label = "hcContent")
    val offset = with(LocalDensity.current) { travel.roundToPx() }
    transition.AnimatedContent(modifier, contentKey = contentKey, transitionSpec = {
        val slide = if (offset == 0) EnterTransition.None else
            slideInVertically(folmeSpring(damping = 1f, response = 0.30f)) { offset }
        ((fadeIn(tween(160)) + slide) togetherWith fadeOut(tween(120))).using(null).apply { targetContentZIndex = 1f }
    }, contentAlignment = alignment) { shown ->
        // Rapid A -> B -> C changes drop B instead of accumulating hidden workbenches.
        if (contentKey(shown) == contentKey(transition.currentState) || contentKey(shown) == contentKey(transition.targetState)) {
            // Cache each page's drawing while its parent translates/fades it.
            Box(Modifier.graphicsLayer().then(if (contentKey(shown) == contentKey(value)) Modifier else Modifier
                .clearAndSetSemantics { }
                .focusProperties { canFocus = false }
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                    }
                })) { CompositionLocalProvider(LocalHukoriContentActive provides (LocalHukoriContentActive.current && contentKey(shown)==contentKey(value))) { content(shown) } }
        }
    }
}

/** One size owner for a compact panel, including loading/results and forward/back navigation. */
@Composable
fun <T> HukoriPanelSwap(value: T, backwards: Boolean, modifier: Modifier = Modifier,
    contentKey: (T) -> Any?, content: @Composable (T) -> Unit) {
    HukoriMeasuredSwap(value, modifier, contentKey, if (backwards) -12.dp else 12.dp, scene = HukoriMotionScene.Panel, content = content)
}

/** Form mode/content changes share one height owner; IME and text edits are not keys. */
@Composable
fun <T> HukoriFormSwap(value: T, modifier: Modifier = Modifier,
    contentKey: (T) -> Any? = { it }, animateHeight: Boolean = true, content: @Composable (T) -> Unit) {
    HukoriMeasuredSwap(value, modifier, contentKey, 0.dp, animateHeight, content = content)
}
