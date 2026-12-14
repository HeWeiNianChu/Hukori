package com.hewei.hukori.ui.design

import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.GlassPreferences
import com.hewei.hukori.ui.design.glass.*
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.material.*

/** The root popup host is outside the recorded page, including its bars. */
val LocalOverlayBackdrop = staticCompositionLocalOf<HukoriBackdrop?> { null }
val LocalRailTitleAlpha = staticCompositionLocalOf<() -> Float> { { 1f } }

@Composable
fun glassBackdrop(source: HukoriBackdrop? = LocalBarBackdrop.current, usesGlass: Boolean = LocalAppearance.current.usesGlass): Backdrop? {
    return if (glassEffectsActive(usesGlass)) source?.sampling else null
}

@Composable
fun glassEffectsActive(usesGlass: Boolean = LocalAppearance.current.usesGlass): Boolean = Build.VERSION.SDK_INT >= 33 && usesGlass &&
    LocalAppearance.current.glassEffectsEnabled && rememberHukoriBlurAvailable()

/** Official solid fallback retains a rim shader unless the stroke is explicitly removed. */
@Composable
fun glassStroke(stroke: EdgeStroke?, usesGlass: Boolean = LocalAppearance.current.usesGlass): EdgeStroke? = stroke.takeIf { glassEffectsActive(usesGlass) }

@Composable
fun HukoriPopupScaffold(content: @Composable () -> Unit) {
    val backdrop = rememberHukoriBackdrop()
    val capture = LocalAppearance.current.samplesBackdrop
    val topLayer = remember { TopLayerState() }
    var overlayCaptureReady by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        withFrameNanos { }
        overlayCaptureReady = true
    }
    CompositionLocalProvider(
        LocalOverlayBackdrop provides backdrop,
        LocalTopLayer provides topLayer,
    ) {
        Scaffold(contentWindowInsets = WindowInsets(0, 0, 0, 0)) {
            Box(Modifier.fillMaxSize()) {
                Box(Modifier.fillMaxSize().then(if (capture && overlayCaptureReady) backdrop?.captureModifier ?: Modifier else Modifier)) {
                    content()
                }
                TopLayerHost(topLayer)
            }
        }
    }
}

/** Preserve the official recipe at 100%; overrides only affect material, never foreground. */
fun GlassPreferences.applyTo(style: GlassStyle): GlassStyle = style.copy(edge = style.edge.copy(
    width = style.edge.width * ((edgeWidthPercent ?: 100) / 100f),
    thickness = style.edge.thickness * ((refractionPercent ?: 100) / 100f),
))

fun GlassPreferences.applyTo(material: GlassMaterial): GlassMaterial {
    val requestedBlur = blurRadiusDp?.dp ?: material.blurRadius
    val requestedStrength = (tintPercent ?: 100) / 100f
    // Enforce a legibility floor so setting both blur and tint to 0 never turns bars into invisible floating text.
    val lowContrast = requestedBlur < 6.dp && requestedStrength < 0.35f
    val effectiveBlur = if (lowContrast) maxOf(requestedBlur, 8.dp) else requestedBlur
    val strength = if (lowContrast) maxOf(requestedStrength, 0.35f) else requestedStrength
    fun GlassColorLayer.adjust() = copy(color = color.copy(alpha = (color.alpha * strength).coerceIn(0f, 1f)))
    return material.copy(
        blurRadius = effectiveBlur,
        first = material.first.adjust(), second = material.second?.adjust(), third = material.third?.adjust(),
    )
}

/** A popup's presentation is latched through its exit animation; its draft is owned by its caller. */
@Composable
fun rememberPopupGlass(show: Boolean, current: Boolean = LocalAppearance.current.usesGlass): Boolean {
    var latched by remember { mutableStateOf(current) }
    var previous by remember { mutableStateOf(false) }
    if (show && !previous) latched = current
    SideEffect { previous = show }
    return latched
}
