package com.hewei.hukori.ui.design

import androidx.compose.animation.CapturedAnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.hewei.hukori.ui.design.glass.LocalBarBackdrop
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassNavigationRailDefaults
import top.yukonga.miuix.kmp.glass.glass
import top.yukonga.miuix.kmp.glass.glassShadow
import top.yukonga.miuix.kmp.material.GlassDefaults
import top.yukonga.miuix.kmp.material.GlassShadows
import top.yukonga.miuix.kmp.material.GlassShape
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.MiuixIndication

val LocalHukoriUndo = staticCompositionLocalOf<HukoriUndoController?> { null }

/**
 * Coordinates 5-second undoable actions.
 *
 * Each entry settles at most once: either [undo] restores the previous state,
 * or [commitPending] finalizes a deferred delete (on timeout, superseding action,
 * or lifecycle stop/dispose).
 */
@Stable
class HukoriUndoController {
    class Entry internal constructor(
        val id: Long,
        val message: String,
        val durationMs: Long,
        val actionLabel: String,
        private val onUndo: () -> Unit,
        private val onCommit: () -> Unit,
    ) {
        private var settled = false

        internal fun performUndo(): Boolean {
            if (settled) return false
            settled = true
            onUndo()
            return true
        }

        internal fun performCommit(): Boolean {
            if (settled) return false
            settled = true
            onCommit()
            return true
        }
    }

    private var nextId = 0L

    var current by mutableStateOf<Entry?>(null)
        private set

    var measuredHeightPx by mutableIntStateOf(0)
        internal set

    fun showUndo(
        message: String,
        durationMs: Long = 5_000L,
        actionLabel: String = "撤销",
        onUndo: () -> Unit,
        onCommit: () -> Unit = {},
    ): Long {
        require(durationMs > 0L) { "Undo durationMs must be positive" }
        val previous = current
        val id = ++nextId
        val next = Entry(
            id = id,
            message = message,
            durationMs = durationMs,
            actionLabel = actionLabel,
            onUndo = onUndo,
            onCommit = onCommit,
        )
        current = next
        previous?.performCommit()
        return id
    }

    fun undo(expectedId: Long? = null): Boolean {
        val active = current ?: return false
        if (expectedId != null && active.id != expectedId) return false
        current = null
        return active.performUndo()
    }

    fun commitPending(expectedId: Long? = null): Boolean {
        val active = current ?: return false
        if (expectedId != null && active.id != expectedId) return false
        current = null
        return active.performCommit()
    }
}

private val UndoDropShadow = Shadow(
    radius = 12.dp,
    color = Color.Black,
    alpha = 0.14f,
)

@Composable
fun HukoriUndoCapsuleHost(
    controller: HukoriUndoController,
    modifier: Modifier = Modifier,
) {
    val entry = controller.current
    val snapshot = rememberPopupSnapshot(entry != null, entry)
    val accessibilityManager = LocalAccessibilityManager.current
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(entry?.id) {
        val active = entry ?: return@LaunchedEffect
        val timeout = accessibilityManager?.calculateRecommendedTimeoutMillis(
            originalTimeoutMillis = active.durationMs,
            containsIcons = true,
            containsText = true,
            containsControls = true,
        )?.coerceAtLeast(active.durationMs) ?: active.durationMs
        delay(timeout)
        controller.commitPending(active.id)
    }

    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                controller.commitPending()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.commitPending()
        }
    }

    val slideOffsetPx = with(LocalDensity.current) { 16.dp.roundToPx() }
    val appearance = LocalAppearance.current
    val usesGlass = rememberPopupGlass(entry != null, appearance.usesGlass)
    val backdrop = glassBackdrop(LocalOverlayBackdrop.current ?: LocalBarBackdrop.current, usesGlass)
    val capsuleShape = remember { GlassShape(24.dp) }

    Box(modifier = modifier, contentAlignment = Alignment.BottomCenter) {
        CapturedAnimatedVisibility(
            visible = entry != null,
            enter = fadeIn() + slideInVertically(initialOffsetY = { slideOffsetPx }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { slideOffsetPx }),
        ) {
            val rendered = snapshot ?: return@CapturedAnimatedVisibility
            val surfaceModifier = if (backdrop != null) {
                val stroke = glassStroke(GlassNavigationRailDefaults.stroke(), usesGlass)
                Modifier
                    .glassShadow(capsuleShape, GlassShadows.Float)
                    .glass(
                        backdrop = backdrop,
                        shape = capsuleShape,
                        style = GlassDefaults.Style,
                        material = GlassNavigationRailDefaults.material(),
                        stroke = { stroke },
                        shading = false,
                    )
            } else {
                Modifier
                    .dropShadow(RoundedCornerShape(24.dp), UndoDropShadow)
                    .squircleBackground(MiuixTheme.colorScheme.surfaceContainerHighest, 24.dp)
            }

            Row(
                modifier = Modifier
                    .onSizeChanged { controller.measuredHeightPx = it.height }
                    .widthIn(min = 180.dp, max = 420.dp)
                    .padding(horizontal = 12.dp)
                    .then(surfaceModifier)
                    .defaultMinSize(minHeight = 48.dp)
                    .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag("hukori_undo_capsule"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = AppSymbols.Delete,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Text(
                    text = rendered.message,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                val interactionSource = remember(rendered.id) { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 56.dp, minHeight = 36.dp)
                        .clip(CircleShape)
                        .background(MiuixTheme.colorScheme.primary)
                        .clickable(
                            enabled = entry?.id == rendered.id,
                            interactionSource = interactionSource,
                            indication = MiuixIndication(),
                            role = Role.Button,
                            onClick = { controller.undo(rendered.id) },
                        )
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                        .testTag("hukori_undo_action"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = rendered.actionLabel,
                        style = MiuixTheme.textStyles.footnote1,
                        fontWeight = FontWeight.SemiBold,
                        color = MiuixTheme.colorScheme.onPrimary,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
