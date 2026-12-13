package com.hewei.hukori.ui

// Adapted from Mishka AppIcon.kt (Copyright YuKongA / Mishka contributors, GPL-3.0).

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.hewei.hukori.ui.design.AppSymbols
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun AppIcon(
    packageName: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    missing: Boolean = false,
) {
    val cached = if (missing) null else AppIconCache.getFromCache(packageName)
    if (cached != null) {
        Image(
            bitmap = cached,
            contentDescription = null,
            modifier = modifier.size(size),
        )
        return
    }
    val context = LocalContext.current
    val sizePx = with(LocalDensity.current) { size.roundToPx() }
    var image by remember(packageName, missing) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(packageName, missing) { mutableStateOf(missing) }

    if (image == null && !missing && !failed) {
        LaunchedEffect(packageName, sizePx) {
            val loaded = AppIconCache.loadIcon(context, packageName, sizePx)
            if (loaded != null) {
                image = loaded
            } else {
                failed = true
            }
        }
    }

    Box(modifier = modifier.size(size)) {
        AppIconOrPlaceholder(image, size, failed)
    }
}

@Composable
private fun AppIconOrPlaceholder(image: ImageBitmap?, size: Dp, showFallbackGlyph: Boolean) {
    if (image != null) {
        Image(
            bitmap = image,
            contentDescription = null,
            modifier = Modifier.size(size),
        )
    } else {
        Box(
            modifier = Modifier
                .size(size)
                .squircleBackground(MiuixTheme.colorScheme.secondaryContainer, 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            if (showFallbackGlyph) {
                Icon(
                    imageVector = AppSymbols.Apps,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.size(size * 0.55f),
                )
            }
        }
    }
}

/** Compact preview strip showing up to 3 member app icons for an Application Set card. */
@Composable
internal fun AppIconPreviewStrip(
    packageNames: List<String>,
    modifier: Modifier = Modifier,
    iconSize: Dp = 26.dp,
) {
    val preview = remember(packageNames) { packageNames.take(3) }
    if (preview.isEmpty()) {
        Box(
            modifier = modifier
                .size(iconSize)
                .squircleBackground(MiuixTheme.colorScheme.secondaryContainer, 8.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = AppSymbols.Apps,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.size(iconSize * 0.65f),
            )
        }
    } else {
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            preview.forEach { pkg ->
                AppIcon(packageName = pkg, size = iconSize)
            }
        }
    }
}
