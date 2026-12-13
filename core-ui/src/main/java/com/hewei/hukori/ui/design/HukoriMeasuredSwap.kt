package com.hewei.hukori.ui.design

import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.*
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Native size/transition lifecycle; only the current branch may own form edges and input. */
@Composable internal fun <T> HukoriMeasuredSwap(
    value: T, modifier: Modifier, contentKey: (T) -> Any?, travel: Dp,
    animateHeight: Boolean = true, scene: HukoriMotionScene = HukoriMotionScene.Field,
    content: @Composable (T) -> Unit,
) {
    val policy = LocalHukoriParentMotion.current
    var retained by remember { mutableStateOf(value) }
    if (policy != HukoriParentMotion.FREEZE) retained = value
    val target = if (policy == HukoriParentMotion.FREEZE) retained else value
    val targetKey = contentKey(target)
    val transition = updateTransition(target, label = "hukori_form_swap")
    val snap = policy == HukoriParentMotion.SNAP
    val saved = rememberSaveableStateHolder()
    val boundary = LocalHukoriLayoutBoundaryLines.current
    var incomingEdges by remember { mutableStateOf(boundary) }
    val active = LocalHukoriContentActive.current
    val density = LocalDensity.current
    val offset = with(density) { travel.roundToPx() }
    Layout(modifier = modifier.clipToBounds(), content = {
        transition.AnimatedContent(contentKey = contentKey, contentAlignment = Alignment.TopStart,
            transitionSpec = {
                val entering = if (snap) EnterTransition.None else fadeIn(tween(HukoriFoldMotion.EnterMillis.toInt(), delayMillis = HukoriFoldMotion.ExitMillis.toInt())) +
                    slideInHorizontally(spring(dampingRatio = 1f, stiffness = scene.stiffness)) { offset }
                val leaving = if (snap) ExitTransition.None else fadeOut(tween(HukoriFoldMotion.ExitMillis.toInt())) +
                    slideOutHorizontally(spring(dampingRatio = 1f, stiffness = scene.stiffness)) { -offset }
                (entering togetherWith leaving).using(if (animateHeight && !snap) SizeTransform { _, _ ->
                    scene.sizeAnimationSpec(density.density)
                } else null)
            }) { shown ->
            val key = contentKey(shown)
            // Native transition can retain interrupted branches; only two need rendering/state.
            if (key == targetKey || key == contentKey(transition.currentState)) {
                val interactive = active && key == targetKey
                val childPolicy = when {
                    !interactive || policy == HukoriParentMotion.FREEZE -> HukoriParentMotion.FREEZE
                    snap || transition.isRunning -> HukoriParentMotion.SNAP
                    else -> HukoriParentMotion.NONE
                }
                saved.SaveableStateProvider(key ?: "hukori_null_branch") {
                    CompositionLocalProvider(LocalHukoriContentActive provides interactive, LocalHukoriParentMotion provides childPolicy) {
                        Layout(content = { Box(Modifier.hukoriContentInteraction(interactive)) { content(shown) } }) { children, constraints ->
                            val child = children.single().measure(constraints.copy(minHeight = 0))
                            val edges = child.hukoriBoundaryLines(boundary, child.height > 0)
                            if (key == targetKey) incomingEdges = edges
                            layout(child.width, child.height, edges) { child.placeRelative(0, 0) }
                        }
                    }
                }
            }
        }
    }) { measurables, constraints ->
        val child = measurables.single().measure(constraints)
        layout(child.width, child.height, if (child.height > 0) incomingEdges else boundary) { child.placeRelative(0, 0) }
    }
}

/** Only explicit content keys animate; typing, IME and window size changes stay direct. */
@Composable fun Modifier.hukoriAnimatedHeight(contentKey: Any?, enabled: Boolean = true): Modifier =
    then(HeightMotionElement(contentKey, enabled, LocalHukoriParentMotion.current))

private data class HeightMotionElement(val key: Any?, val enabled: Boolean, val policy: HukoriParentMotion) : ModifierNodeElement<HeightMotionNode>() {
    override fun create() = HeightMotionNode(key, enabled, policy)
    override fun update(node: HeightMotionNode) { node.update(key, enabled, policy) }
    override fun InspectorInfo.inspectableProperties() { name = "hukoriAnimatedHeight"; properties["contentKey"] = key }
}

/** Measurement coordination is local; Compose Animatable owns frames, velocity and duration scale. */
private class HeightMotionNode(private var key: Any?, private var enabled: Boolean,
    private var policy: HukoriParentMotion) : Modifier.Node(), LayoutModifierNode, LayoutAwareModifierNode {
    private var height by mutableFloatStateOf(Float.NaN)
    private var animation: Animatable<Float, AnimationVector1D>? = null
    private var previousConstraints: Constraints? = null
    private var previousDensity = 0f
    private var target = 0f
    private var keyChanged = false
    private var pending: Pair<Float, Boolean>? = null
    private var job: Job? = null

    fun update(key: Any?, enabled: Boolean, policy: HukoriParentMotion) {
        keyChanged = keyChanged || this.key != key
        this.key = key; this.enabled = enabled; this.policy = policy
    }

    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val child = measurable.measure(constraints.copy(minHeight = 0))
        val next = child.height.toFloat()
        val geometryChanged = previousConstraints != null && (previousConstraints != constraints || previousDensity != density)
        previousConstraints = constraints; previousDensity = density
        val disabled = !enabled || policy == HukoriParentMotion.SNAP ||
            (coroutineScope.coroutineContext[MotionDurationScale]?.scaleFactor ?: 1f) == 0f
        when {
            height.isNaN() -> { height = next; target = next; animation = Animatable(next) }
            policy == HukoriParentMotion.FREEZE -> { pending = null; job?.cancel() }
            disabled || geometryChanged || !keyChanged && next != target -> {
                target = next; height = next; pending = next to true
            }
            keyChanged && next != target -> { target = next; pending = next to false }
        }
        keyChanged = false
        val viewport = constraints.constrainHeight(height.roundToInt().coerceAtLeast(0))
        val edges = child.hukoriBoundaryLines(emptyMap(), viewport > 0)
        return layout(child.width, viewport, edges) { child.placeRelative(0, 0) }
    }

    override fun onPlaced(coordinates: LayoutCoordinates) {
        val request = pending ?: return
        pending = null
        val native = animation ?: return
        val velocity = native.velocity
        job?.cancel()
        job = coroutineScope.launch {
            if (request.second) native.snapTo(request.first)
            else native.animateTo(request.first,
                HukoriMotionScene.Panel.heightAnimationSpec(previousDensity),
                initialVelocity = velocity) { height = value }
            height = native.value
        }
    }

    override fun onDetach() { job?.cancel(); job = null; animation = null; height = Float.NaN; pending = null }
}
