package com.hewei.hukori.ui.design

import androidx.compose.animation.CapturedAnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.constrainHeight
import top.yukonga.miuix.kmp.anim.folmeSpring

internal enum class HukoriParentMotion { NONE, SNAP, FREEZE }
internal val LocalHukoriParentMotion = compositionLocalOf { HukoriParentMotion.NONE }

@Composable
fun HukoriMotionGroup(content: @Composable () -> Unit) = content()

/**
 * Pure Miuix native CapturedAnimatedVisibility state with smooth spring progress for chevrons
 * and measured boundary-line forwarding for FormLayout 0/6/12dp spacing.
 */
@Stable
class HukoriDisclosureState internal constructor(
    private val expandedInput: State<Boolean>,
    private val progressState: State<Float>,
    val scene: HukoriDisclosureScene,
) {
    val expanded: Boolean get() = expandedInput.value
    internal val visibility = MutableTransitionState(expanded)
    internal var naturalHeight by mutableIntStateOf(0)
    internal var visibleHeight by mutableIntStateOf(0)
    val progress: Float get() = progressState.value
    val running: Boolean get() = !visibility.isIdle || visibility.currentState != expanded
}

@Composable
fun rememberHukoriDisclosureState(expanded: Boolean, scene: HukoriDisclosureScene): HukoriDisclosureState {
    val input = rememberUpdatedState(expanded)
    val progressState = animateFloatAsState(
        targetValue = if (expanded) 1f else 0f,
        animationSpec = folmeSpring(damping = 0.9f, response = 0.28f),
        label = "hukori_disclosure_progress",
    )
    val state = remember(scene) { HukoriDisclosureState(input, progressState, scene) }
    if (LocalHukoriParentMotion.current != HukoriParentMotion.FREEZE) {
        state.visibility.targetState = expanded
    }
    return state
}

@Composable
fun HukoriReveal(state: HukoriDisclosureState, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val inherited = LocalHukoriParentMotion.current
    val active = state.expanded && LocalHukoriContentActive.current
    val saved = rememberSaveableStateHolder()
    val boundaryLines = LocalHukoriLayoutBoundaryLines.current
    var savedLines by remember { mutableStateOf(boundaryLines) }
    val snap = inherited == HukoriParentMotion.SNAP
    val help = state.scene == HukoriDisclosureScene.InlineHelp
    val childPolicy = when {
        inherited == HukoriParentMotion.FREEZE || !active -> HukoriParentMotion.FREEZE
        snap || state.running -> HukoriParentMotion.SNAP
        else -> HukoriParentMotion.NONE
    }
    val sizeSpec = folmeSpring<IntSize>(damping = 0.92f, response = 0.28f)
    val enter = when {
        snap -> EnterTransition.None
        help -> fadeIn() + expandVertically()
        else -> fadeIn() + expandVertically(sizeSpec, expandFrom = Alignment.Top)
    }
    val exit = when {
        snap -> ExitTransition.None
        help -> fadeOut() + shrinkVertically()
        else -> fadeOut() + shrinkVertically(sizeSpec, shrinkTowards = Alignment.Top)
    }
    Layout(
        modifier = modifier.clipToBounds(),
        content = {
            CapturedAnimatedVisibility(
                visibleState = state.visibility,
                enter = enter,
                exit = exit,
                label = "hukori_${state.scene}",
            ) {
                saved.SaveableStateProvider("content") {
                    CompositionLocalProvider(
                        LocalHukoriContentActive provides active,
                        LocalHukoriParentMotion provides childPolicy,
                    ) {
                        Layout(
                            content = {
                                Box(Modifier.hukoriContentInteraction(active), propagateMinConstraints = true) {
                                    content()
                                }
                            },
                        ) { measurables, constraints ->
                            val child = measurables.single().measure(constraints.copy(minHeight = 0))
                            state.naturalHeight = child.height
                            savedLines = child.hukoriBoundaryLines(boundaryLines, child.height > 0, 0)
                            layout(child.width, child.height, savedLines) { child.placeRelative(0, 0) }
                        }
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val child = measurables.singleOrNull()?.measure(constraints.copy(minHeight = 0))
        val height = child?.height ?: 0
        state.visibleHeight = height
        layout(
            child?.width ?: constraints.minWidth,
            constraints.constrainHeight(height),
            if (height > 0) savedLines else boundaryLines,
        ) {
            child?.placeRelative(0, 0)
        }
    }
}

fun Modifier.hukoriContentInteraction(active: Boolean): Modifier = if (active) this else
    clearAndSetSemantics { }.focusProperties { canFocus = false }.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }
