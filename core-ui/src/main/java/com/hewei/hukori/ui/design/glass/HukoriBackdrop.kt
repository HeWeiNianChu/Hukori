package com.hewei.hukori.ui.design.glass

import top.yukonga.miuix.kmp.blur.progressiveTextureBlur
import top.yukonga.miuix.kmp.blur.ProgressiveBlur
import com.hewei.hukori.model.TopBarBlurStyle
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import top.yukonga.miuix.kmp.blur.Backdrop
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import com.hewei.hukori.ui.design.LocalAppearance
import top.yukonga.miuix.kmp.blur.BlurColors
import top.yukonga.miuix.kmp.blur.BlendColorEntry
import top.yukonga.miuix.kmp.blur.textureBlur
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.ui.Modifier
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop

/** Capture page content only; optical consumers must be outside this recorded subtree. */
@Stable
interface HukoriBackdrop {
    val captureModifier: Modifier
    val sampling: top.yukonga.miuix.kmp.blur.Backdrop
}

val LocalBarBackdrop = staticCompositionLocalOf<HukoriBackdrop?> { null }

internal val LocalHukoriBlurAvailable = staticCompositionLocalOf { false }

/** Consumers share the theme's one listener instead of registering one per control. */
@Composable
fun rememberHukoriBlurAvailable(): Boolean = LocalHukoriBlurAvailable.current

/** Match the live system blur preference; owned by the themed window and released with it. */
@Composable
internal fun observeHukoriBlurAvailability(): Boolean {
    if (Build.VERSION.SDK_INT < 33) return false
    val context = LocalContext.current
    val window = remember(context) { context.getSystemService(android.view.WindowManager::class.java) }
    val lowRam = remember(context) { context.getSystemService(android.app.ActivityManager::class.java).isLowRamDevice }
    var enabled by remember(window) { mutableStateOf(window.isCrossWindowBlurEnabled) }
    DisposableEffect(window) {
        val listener = java.util.function.Consumer<Boolean> { enabled = it }
        window.addCrossWindowBlurEnabledListener(context.mainExecutor, listener)
        onDispose { window.removeCrossWindowBlurEnabledListener(listener) }
    }
    return enabled && !lowRam
}

@Composable
fun HukoriBlurredBar(source: HukoriBackdrop? = LocalBarBackdrop.current, modifier: Modifier = Modifier,
    blurStyle: TopBarBlurStyle = LocalAppearance.current.topBarBlurStyle,
    content: @Composable (blurActive: Boolean) -> Unit) {
    val active = !LocalAppearance.current.usesGlass && LocalAppearance.current.blurEnabled && rememberHukoriBlurAvailable() && source != null
    val color = MiuixTheme.colorScheme.background
    val progressive = active && blurStyle == TopBarBlurStyle.PROGRESSIVE
    val effect = if (active && !progressive && Build.VERSION.SDK_INT >= 33) Api33Backdrops.barBlur(source!!, color) else Modifier
    androidx.compose.runtime.CompositionLocalProvider(LocalBarBackdrop provides source) {
    Box(modifier.then(effect)) {
        if (progressive && Build.VERSION.SDK_INT >= 33) {
            Box(Modifier.matchParentSize().then(Api33Backdrops.progressiveBarBlur(source!!, color)))
        }
        content(active)
    }
    }
}

@Composable
fun rememberHukoriBackdrop(): HukoriBackdrop? = if (Build.VERSION.SDK_INT >= 33 &&
    LocalAppearance.current.samplesBackdrop && rememberHukoriBlurAvailable()) Api33Backdrops.rememberSource() else null

@RequiresApi(33)
internal object Api33Backdrops {
    private data class CaptureGeometry(val origin: Offset, val size: IntSize)

    private class Source(val layer: LayerBackdrop) : HukoriBackdrop, Backdrop by layer {
        private var geometry by mutableStateOf<CaptureGeometry?>(null)
        override val sampling: Backdrop get() = this
        override val captureModifier = Modifier.layerBackdrop(layer).onGloballyPositioned {
            geometry = CaptureGeometry(it.positionInWindow(), it.size)
        }

        override fun DrawScope.drawBackdrop(
            density: Density,
            coordinates: LayoutCoordinates?,
            layerBlock: (GraphicsLayerScope.() -> Unit)?,
            downscaleFactor: Float,
        ) {
            // A rail can move/resize the source while its end-aligned FAB stays still.
            // Miuix 04e9b818 only invalidates for the consumer's window position; its
            // mutable LayoutCoordinates reference does not signal this source change.
            // Observe immutable geometry in drawing, keeping the native layer/effects
            // and the consumer's composition, interaction and animation state intact.
            @Suppress("UNUSED_EXPRESSION")
            geometry
            with(layer) { drawBackdrop(density, coordinates, layerBlock, downscaleFactor) }
        }
    }
    @Composable fun rememberSource(): HukoriBackdrop {
        // Scaffold paints outside the captured page. Include its actual base
        // color so an empty page is not sampled as transparent black by a lens.
        val background = MiuixTheme.colorScheme.background
        val layer = rememberLayerBackdrop(onDrawUnderlay = { drawRect(background) })
        return remember(layer) { Source(layer) }
    }
    fun menuBlur(source: HukoriBackdrop, fraction: Float): Modifier = Modifier.textureBlur(
        backdrop = source.sampling, shape = RectangleShape, blurRadius = 14f * fraction.coerceIn(0f, 1f),
    )
    fun progressiveBarBlur(source: HukoriBackdrop, color: Color): Modifier = Modifier.progressiveTextureBlur(
        backdrop = source.sampling,
        shape = RectangleShape,
        gradient = ProgressiveBlur.Top.copy(curve = 1.6f),
        blurRadius = 18f,
        colors = BlurColors(blendColors = listOf(BlendColorEntry(color.copy(alpha = 0.62f)))),
    )
    fun barBlur(source: HukoriBackdrop, color: Color): Modifier = Modifier.textureBlur(
        backdrop = source.sampling,
        shape = RectangleShape,
        blurRadius = 25f,
        colors = BlurColors(blendColors = listOf(BlendColorEntry(color.copy(alpha = 0.8f)))),
    )
}

/** A single uniform blur for the expanded command menu. Never capture this consumer. */
@Composable
fun HukoriMenuBackdrop(source: HukoriBackdrop?, fraction: Float, modifier: Modifier = Modifier) {
    if (Build.VERSION.SDK_INT >= 33 && source != null && LocalAppearance.current.samplesBackdrop && rememberHukoriBlurAvailable()) {
        Box(modifier.then(Api33Backdrops.menuBlur(source, fraction)))
    }
}
