// Copyright 2026, compose-miuix-ui contributors
// SPDX-License-Identifier: Apache-2.0
// Hukori adaptation of Mishka 50dac649116493dc81f8b5c17a5f3e957e6ffef2.
// Changes: independent width/optics, host-owned insets, selected labels, effects lifecycle.

package com.hewei.hukori.ui.design.iosglass.liquid

// Adapted from Kyant0/AndroidLiquidGlass — https://github.com/Kyant0/AndroidLiquidGlass (Apache 2.0).

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseOut
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.Alignment
import androidx.compose.ui.Alignment.Companion.CenterHorizontally
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import com.hewei.hukori.model.BottomBarPreferences
import com.hewei.hukori.model.BottomBarLabels
import top.yukonga.miuix.kmp.blur.Backdrop
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import kotlinx.coroutines.launch
import com.hewei.hukori.ui.design.iosglass.animation.DampedDragAnimation
import com.hewei.hukori.ui.design.iosglass.animation.InteractiveHighlight
import top.yukonga.miuix.kmp.basic.BadgedBox
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.NavigationItem
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.blur
import top.yukonga.miuix.kmp.blur.drawBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.material.EdgeLightSource
import top.yukonga.miuix.kmp.material.EdgePeak
import top.yukonga.miuix.kmp.material.EdgeStroke
import top.yukonga.miuix.kmp.material.drawEdgeStroke
import top.yukonga.miuix.kmp.material.sensor.rememberDeviceTilt
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.Platform
import top.yukonga.miuix.kmp.utils.platform
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

private val LocalIosTabInteractive = staticCompositionLocalOf { true }
private val LocalIosTabScale = staticCompositionLocalOf { { 1f } }

private val iosIndicatorSpecular: EdgeStroke = EdgeStroke(
    width = 1.dp,
    bevel = 2.0.dp,
    color = Color.White.copy(alpha = 0.12f),
    primary = EdgeLightSource(
        x = 0.5f,
        y = -0.3f,
        z = -0.05f,
        color = Color.White,
        intensity = 1f,
    ),
    secondary = EdgeLightSource(
        x = 0.5f,
        y = 0.8f,
        z = -0.5f,
        color = Color.White,
        intensity = 0.4f,
    ),
    peak = EdgePeak.Axial,
)

// 与 HighlightStyle.kt 的 LIGHT_REF 保持同步。
private const val LIGHT_REF_X = 0.5f
private const val LIGHT_REF_Y = 0.7f
private const val GRAVITY_DIR_THRESHOLD_SQ = 0.01f // |g_xy| > 0.1，约 6° 倾斜

// 重力方向角量化步进（3°）：小于一个步进的方向变化肉眼不可辨，不值得一次重绘。
private val GRAVITY_ANGLE_STEP_RAD = (3.0 * PI / 180.0).toFloat()

/**
 * 返回屏幕平面内重力方向角（弧度，已量化到 3° 步进）的 [State]。
 *
 * 刻意只返回 State 而不在组合期读值：传感器以约 50Hz 无节流写入 tilt 快照状态，
 * 若在组合期读取，失效会上浮到整个调用方作用域造成每 tick 重组。消费方应把
 * `State.value` 的读取下沉到 drawBackdrop 的 highlight lambda 内（绘制阶段求值），
 * 让传感器更新只触发 draw 失效；derivedStateOf 的结构相等去重再把 draw 失效频率
 * 从传感器速率降到方向真正跨过量化步进时。
 */
@Composable
private fun rememberQuantizedGravityAngle(): State<Float> {
    val tiltState = rememberDeviceTilt()
    return remember(tiltState) {
        computedStateOf {
            val tilt = tiltState.value
            val gx = tilt.gravityX
            val gy = tilt.gravityY
            val gMagSq = gx * gx + gy * gy
            if (gMagSq > GRAVITY_DIR_THRESHOLD_SQ) {
                (atan2(gy, gx) / GRAVITY_ANGLE_STEP_RAD).roundToInt() * GRAVITY_ANGLE_STEP_RAD
            } else {
                // 近水平放置时屏幕平面内的重力分量方向不稳定，固定指向 (0, -1)
                (-PI / 2).toFloat()
            }
        }
    }
}

/** 由量化后的重力方向角计算双峰高光的主次光源位置，并在其上叠加 [extraDegrees] 的额外旋转。 */
@Composable
private fun rememberGravityRotatedStroke(
    base: EdgeStroke,
    extraDegrees: Float,
): State<EdgeStroke> {
    val gravityAngle = rememberQuantizedGravityAngle()
    return remember(gravityAngle, base, extraDegrees) {
        computedStateOf {
            val rad = gravityAngle.value + (extraDegrees * PI / 180.0).toFloat()
            val opposite = rad + PI.toFloat()
            base.copy(
                primary = base.primary.copy(
                    x = LIGHT_REF_X + cos(rad),
                    y = LIGHT_REF_Y + sin(rad),
                ),
                secondary = base.secondary.copy(
                    x = LIGHT_REF_X + cos(opposite),
                    y = LIGHT_REF_Y + sin(opposite),
                ),
            )
        }
    }
}

@Composable
internal fun IosLiquidGlassNavigationBar(
    items: List<NavigationItem>,
    selectedIndex: Int,
    onItemClick: (Int) -> Unit,
    backdrop: Backdrop?,
    isBlurActive: Boolean,
    isDark: Boolean,
    showLabels: Boolean,
    settings: BottomBarPreferences,
    modifier: Modifier = Modifier,
    badge: (Int) -> (@Composable () -> Unit)? = { null },
) {
    val pillShape = remember { CircleShape }
    val accentColor = MiuixTheme.colorScheme.primary
    val tabContentColor = MiuixTheme.colorScheme.onSurface
    val surfaceContainer = MiuixTheme.colorScheme.surfaceContainer
    val optics = settings.effectiveIosGlass
    val lifecycleOwner = LocalLifecycleOwner.current
    var animatorsEnabled by remember {
        mutableStateOf(runCatching { android.animation.ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                animatorsEnabled = runCatching { android.animation.ValueAnimator.areAnimatorsEnabled() }.getOrDefault(true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val lowContrastFloor = optics.blurRadiusDp < 6 && optics.opacityPercent < 40
    val effectiveBlurDp = if (lowContrastFloor) maxOf(optics.blurRadiusDp, 8) else optics.blurRadiusDp
    val effectiveAlpha = if (lowContrastFloor) maxOf(optics.opacityPercent / 100f, 0.45f) else (optics.opacityPercent / 100f).coerceIn(0.25f, 1f)
    val containerColor = if (isBlurActive) surfaceContainer.copy(alpha = effectiveAlpha) else surfaceContainer

    val tabsBackdrop = rememberLayerBackdrop()
    val density = LocalDensity.current
    val isLtr = LocalLayoutDirection.current == LayoutDirection.Ltr
    val animationScope = rememberCoroutineScope()
    val tabsCount = items.size

    var tabWidthPx by remember { mutableFloatStateOf(0f) }
    var totalWidthPx by remember { mutableFloatStateOf(0f) }

    val offsetAnimation = remember { Animatable(0f) }
    val rubberBandPx = with(density) { 4.dp.toPx() }
    val panelOffset by remember(rubberBandPx, animatorsEnabled) {
        computedStateOf {
            if (!animatorsEnabled || totalWidthPx == 0f) {
                0f
            } else {
                val fraction = (offsetAnimation.value / totalWidthPx).coerceIn(-1f, 1f)
                rubberBandPx * fraction.sign * EaseOut.transform(abs(fraction))
            }
        }
    }

    var currentIndex by remember { mutableIntStateOf(selectedIndex) }
    val onItemClickUpdated by rememberUpdatedState(onItemClick)

    fun indexAt(positionX: Float): Int {
        if (tabWidthPx == 0f) return currentIndex
        val horizontalPaddingPx = with(density) { 4.dp.toPx() }
        val logicalX = if (isLtr) positionX else totalWidthPx - positionX
        return ((logicalX - horizontalPaddingPx) / tabWidthPx)
            .toInt()
            .coerceIn(0, tabsCount - 1)
    }

    val dampedDrag = remember(animationScope, tabsCount, density, isLtr) {
        DampedDragAnimation(
            animationScope = animationScope,
            initialValue = selectedIndex.toFloat(),
            valueRange = 0f..(tabsCount - 1).toFloat(),
            visibilityThreshold = 0.001f,
            initialScale = 1f,
            pressedScale = 78f / 56f,
            canDrag = { offset ->
                offset.x in 0f..totalWidthPx
            },
            onDragStarted = { position -> updateValue(indexAt(position.x).toFloat()) },
            onDragStopped = {
                val targetIndex = targetValue.roundToInt().coerceIn(0, tabsCount - 1)
                currentIndex = targetIndex
                onItemClickUpdated(targetIndex)
                updateValue(targetIndex.toFloat())
                animationScope.launch {
                    offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f))
                }
            },
            onDragCancelled = {
                updateValue(currentIndex.toFloat())
                animationScope.launch {
                    offsetAnimation.animateTo(0f, spring(1f, 300f, 0.5f))
                }
            },
            onDrag = { _, dragAmount ->
                if (tabWidthPx > 0f && dragAmount.x != 0f) {
                    updateValue(
                        (targetValue + dragAmount.x / tabWidthPx * if (isLtr) 1f else -1f)
                            .coerceIn(0f, (tabsCount - 1).toFloat()),
                    )
                    animationScope.launch {
                        offsetAnimation.snapTo(offsetAnimation.value + dragAmount.x)
                    }
                }
            },
        )
    }

    LaunchedEffect(selectedIndex) {
        if (currentIndex != selectedIndex) {
            currentIndex = selectedIndex
            dampedDrag.animateToValue(selectedIndex.toFloat())
        }
    }

    fun activateTab(index: Int) {
        if (index !in 0 until tabsCount) return
        currentIndex = index
        onItemClickUpdated(index)
        dampedDrag.animateToValue(index.toFloat())
    }

    // dampedDrag 必须在 remember 键里：density 变化（如 DPI 缩放调整）会重建 dampedDrag，
    // 若本实例存活，position lambda 捕获的仍是旧 dampedDrag（其 value 已冻结）与旧 panelOffset
    // 委托，按压高亮不再跟手；以 dampedDrag 身份为键重建可同时刷新这两处捕获。
    val interactiveHighlight = remember(animationScope, tabWidthPx, dampedDrag) {
        InteractiveHighlight(
            animationScope = animationScope,
            position = { layerSize, _ ->
                Offset(
                    x = if (isLtr) {
                        (dampedDrag.value + 0.5f) * tabWidthPx + panelOffset
                    } else {
                        layerSize.width - (dampedDrag.value + 0.5f) * tabWidthPx + panelOffset
                    },
                    y = layerSize.height / 2f,
                )
            },
        )
    }

    // 仅持有 State，不在组合期读值；在下方 onDrawFront（绘制阶段）内消费，
    // 使传感器更新只触发 draw 失效而非整个导航栏作用域的重组。
    // 系统开启减少动画时关闭 50Hz 重力倾斜高光，改用静态高光。
    val baseStroke = if (isBlurActive && animatorsEnabled) rememberGravityRotatedStroke(iosIndicatorSpecular, extraDegrees = -45f) else rememberUpdatedState(iosIndicatorSpecular)
    val pillStroke = if (isBlurActive && animatorsEnabled) rememberGravityRotatedStroke(iosIndicatorSpecular, extraDegrees = 90f) else rememberUpdatedState(iosIndicatorSpecular)

    val combinedBackdrop = backdrop?.let { rememberCombinedBackdrop(it, tabsBackdrop) }

    val containerHeight = if (showLabels) 62.dp else 56.dp
    val indicatorHeight = if (showLabels) 54.dp else 48.dp

    val tabsContent: @Composable RowScope.() -> Unit = {
        val tabScale = LocalIosTabScale.current
        val interactive = LocalIosTabInteractive.current
        items.forEachIndexed { index, item ->
            Column(
                modifier = Modifier
                    .testTag("bottom_tab_$index")
                    .semantics(mergeDescendants = true) {
                        selected = index == currentIndex
                        role = Role.Tab
                        onClick {
                            if (interactive) activateTab(index)
                            interactive
                        }
                    }
                    .onKeyEvent { event ->
                        val activationKey = event.key == Key.Enter ||
                                event.key == Key.NumPadEnter || event.key == Key.Spacebar
                        if (activationKey && interactive) {
                            if (event.type == KeyEventType.KeyUp) activateTab(index)
                            true
                        } else {
                            false
                        }
                    }
                    .focusable(enabled = interactive)
                    .weight(1f)
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .fillMaxHeight()
                    .graphicsLayer {
                        val s = tabScale()
                        scaleX = s
                        scaleY = s
                    },
                verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
                horizontalAlignment = CenterHorizontally,
            ) {
                BadgedBox(badge = { badge(index)?.invoke() }) {
                    Icon(
                        modifier = Modifier.size(if (showLabels) 22.dp else 24.dp),
                        imageVector = item.icon,
                        // 显示 label 时图标为纯装饰（相邻 label 已描述该项），置 null 避免 TalkBack 重复朗读。
                        contentDescription = if (showLabels && (settings.labels == BottomBarLabels.ALL || index == currentIndex)) null else item.label,
                    )
                }
                if (showLabels && (settings.labels == BottomBarLabels.ALL || index == currentIndex)) {
                    Text(
                        text = item.label,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        BoxWithConstraints(
            modifier = Modifier.fillMaxWidth(),
        ) {
            val horizontalPadding = settings.horizontalInsetDp(maxWidth.value, tabsCount).dp
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.width(horizontalPadding))
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    CompositionLocalProvider(LocalContentColor provides tabContentColor) {
                        Row(
                            modifier = Modifier
                                .selectableGroup()
                                .onSizeChanged { coords ->
                                    totalWidthPx = coords.width.toFloat()
                                    val contentWidthPx = totalWidthPx - with(density) { 8.dp.toPx() }
                                    tabWidthPx = (contentWidthPx / tabsCount).coerceAtLeast(0f)
                                }
                                .graphicsLayer { translationX = panelOffset }
                                .dropShadow(
                                    shape = pillShape,
                                    shadow = Shadow(
                                        radius = 10.dp,
                                        color = Color.Black,
                                        alpha = if (isDark) 0.2f else 0.1f,
                                    ),
                                )
                                .then(
                                    if (isBlurActive && backdrop != null) {
                                        Modifier.drawBackdrop(
                                            backdrop = backdrop,
                                            shape = { pillShape },
                                            effects = {
                                                padding = maxOf(padding, 40.dp.toPx())
                                                vibrancy()
                                                blur(
                                                    effectiveBlurDp.dp.toPx(),
                                                    effectiveBlurDp.dp.toPx(),
                                                )
                                                if (animatorsEnabled) {
                                                    lens(
                                                        refractionHeight = optics.lensRadiusDp.dp.toPx(),
                                                        refractionAmount = optics.refractionDp.dp.toPx(),
                                                    )
                                                }
                                            },
                                            onDrawFront = {
                                                drawEdgeStroke(
                                                    shape = pillShape,
                                                    stroke = baseStroke.value,
                                                    alpha = 0.75f,
                                                )
                                            },
                                            layerBlock = {
                                                if (animatorsEnabled) {
                                                    val width = size.width.coerceAtLeast(1f)
                                                    val s = lerp(1f, 1f + 16.dp.toPx() / width, dampedDrag.pressProgress)
                                                    scaleX = s
                                                    scaleY = s
                                                }
                                            },
                                            onDrawSurface = { drawRect(containerColor) },
                                        )
                                    } else {
                                        Modifier.background(containerColor, pillShape)
                                    },
                                )
                                .then(
                                    if (isBlurActive && animatorsEnabled) {
                                        interactiveHighlight.modifier.then(interactiveHighlight.gestureModifier)
                                    } else Modifier
                                )
                                .then(dampedDrag.modifier)
                                .height(containerHeight)
                                .padding(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            content = tabsContent,
                        )
                    }

                    if (isBlurActive && backdrop != null) {
                        val selectedPillFill = if (isDark) accentColor.copy(alpha = 0.22f) else accentColor.copy(alpha = 0.14f)
                        CompositionLocalProvider(
                            LocalIosTabInteractive provides false,
                            LocalIosTabScale provides { if (animatorsEnabled) lerp(1f, 1.2f, dampedDrag.pressProgress) else 1f },
                            LocalContentColor provides accentColor,
                        ) {
                            Box(
                                modifier = Modifier
                                    .clearAndSetSemantics {}
                                    .alpha(0f)
                                    .layerBackdrop(tabsBackdrop)
                                    .graphicsLayer { translationX = panelOffset }
                                    .drawBackdrop(
                                        backdrop = backdrop,
                                        shape = { pillShape },
                                        effects = {
                                            vibrancy()
                                            blur(effectiveBlurDp.dp.toPx(), effectiveBlurDp.dp.toPx())
                                            if (animatorsEnabled) {
                                                lens(
                                                    refractionHeight = optics.lensRadiusDp.dp.toPx(),
                                                    refractionAmount = optics.refractionDp.dp.toPx(),
                                                )
                                            }
                                        },
                                        onDrawSurface = { drawRect(containerColor) },
                                    )
                                    .then(if (animatorsEnabled) interactiveHighlight.modifier else Modifier)
                                    .height(indicatorHeight)
                                    .fillMaxWidth(),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                // Composite selected pill fill BELOW selected tab icon and label for crisp contrast.
                                if (tabWidthPx > 0f) {
                                    val tabWidthDp = with(density) { tabWidthPx.toDp() }
                                    Box(
                                        modifier = Modifier
                                            .padding(horizontal = 4.dp)
                                            .graphicsLayer {
                                                val progressOffset = dampedDrag.value * tabWidthPx
                                                translationX = if (isLtr) progressOffset else -progressOffset
                                                if (animatorsEnabled && isBlurActive && combinedBackdrop != null) {
                                                    scaleX = dampedDrag.scaleX
                                                    scaleY = dampedDrag.scaleY
                                                    val v = dampedDrag.velocity / 10f
                                                    scaleX /= 1f - (v * 0.75f).coerceIn(-0.2f, 0.2f)
                                                    scaleY *= 1f - (v * 0.25f).coerceIn(-0.2f, 0.2f)
                                                    alpha = 1f - 0.65f * dampedDrag.pressProgress
                                                }
                                            }
                                            .background(selectedPillFill, pillShape)
                                            .height(indicatorHeight)
                                            .width(tabWidthDp),
                                    )
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(indicatorHeight)
                                        .padding(horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    content = tabsContent,
                                )
                            }
                        }
                    }

                    if (tabWidthPx > 0f) {
                        val tabWidthDp = with(density) { tabWidthPx.toDp() }
                        if (isBlurActive && combinedBackdrop != null) {
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 4.dp)
                                    .graphicsLayer {
                                        val singleTabWidth = tabWidthPx
                                        val progressOffset = dampedDrag.value * singleTabWidth
                                        translationX = if (isLtr) progressOffset + panelOffset else -progressOffset + panelOffset
                                    }
                                    .drawBackdrop(
                                        backdrop = combinedBackdrop,
                                        shape = { pillShape },
                                        effects = {
                                            if (animatorsEnabled) {
                                                val progress = dampedDrag.pressProgress
                                                lens(
                                                    refractionHeight = 10.dp.toPx() * progress * optics.lensRadiusDp / 24f,
                                                    refractionAmount = 14.dp.toPx() * progress * optics.refractionDp / 24f,
                                                    depthEffect = true,
                                                    chromaticAberration = 0.5f,
                                                )
                                            }
                                        },
                                        onDrawFront = {
                                            drawEdgeStroke(
                                                shape = pillShape,
                                                stroke = pillStroke.value,
                                                alpha = if (animatorsEnabled) dampedDrag.pressProgress else 0f,
                                            )
                                        },
                                        layerBlock = {
                                            if (animatorsEnabled) {
                                                scaleX = dampedDrag.scaleX
                                                scaleY = dampedDrag.scaleY
                                                val v = dampedDrag.velocity / 10f
                                                scaleX /= 1f - (v * 0.75f).coerceIn(-0.2f, 0.2f)
                                                scaleY *= 1f - (v * 0.25f).coerceIn(-0.2f, 0.2f)
                                            }
                                        },
                                    )
                                    .then(
                                        if (animatorsEnabled) {
                                            Modifier.innerShadow(shape = pillShape) {
                                                InnerShadow(
                                                    radius = 8.dp * dampedDrag.pressProgress,
                                                    color = Color.Black.copy(alpha = 0.15f),
                                                    alpha = dampedDrag.pressProgress,
                                                )
                                            }
                                        } else Modifier,
                                    )
                                    .height(indicatorHeight)
                                    .width(tabWidthDp),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 4.dp)
                                    .graphicsLayer {
                                        val progressOffset = dampedDrag.value * tabWidthPx
                                        translationX = if (isLtr) progressOffset + panelOffset else -progressOffset + panelOffset
                                    }
                                    .clip(pillShape)
                                    .background(accentColor.copy(alpha = 0.15f), pillShape)
                                    .height(indicatorHeight)
                                    .width(tabWidthDp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                CompositionLocalProvider(LocalIosTabInteractive provides false, LocalContentColor provides accentColor) {
                                    Row(
                                        modifier = Modifier
                                            .clearAndSetSemantics {}
                                            .wrapContentWidth(align = Alignment.Start, unbounded = true)
                                            .requiredWidth(with(density) { (totalWidthPx - 8.dp.toPx()).toDp() })
                                            .height(indicatorHeight)
                                            .graphicsLayer {
                                                val progressOffset = dampedDrag.value * tabWidthPx
                                                translationX = if (isLtr) -progressOffset else progressOffset
                                            },
                                        verticalAlignment = Alignment.CenterVertically,
                                        content = tabsContent,
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.width(horizontalPadding))
            }
        }
    }
}
