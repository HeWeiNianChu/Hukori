package com.hewei.hukori.ui.design

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

val HukoriCompactDialogMargin = 4.dp

/** Miuix consumes the insets; this only selects compact vertical margins. */
@Composable fun isCompactHukoriDialogWindow(): Boolean {
    val density = LocalDensity.current
    val insets = WindowInsets.safeDrawing.union(WindowInsets.ime)
    val available = LocalWindowInfo.current.containerSize.height - insets.getTop(density) - insets.getBottom(density)
    return with(density) { available.toDp() < 240.dp }
}

/** Keep actions fixed when a readable field fits, otherwise scroll the same content tree. */
@Composable fun HukoriDialogBody(
    actions: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    scrollState: ScrollState = rememberScrollState(),
    verticalContentPadding: Dp = 0.dp,
    content: @Composable () -> Unit,
) {
    val wholeScroll = rememberScrollState()
    val fontScale = LocalDensity.current.fontScale
    val fieldHeight = hukoriSingleLineInputHeight()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // Reserve the full mixed-font/label line box, not merely a 48dp touch target.
        val scrollTogether = maxHeight < fieldHeight + maxOf(48.dp, 24.dp + 22.dp * fontScale) + 12.dp + verticalContentPadding * 2
        // Keep the first and last gaps at rest and let them scroll out of a very short viewport.
        Column(Modifier.fillMaxWidth().then(if (scrollTogether) Modifier.verticalScroll(wholeScroll) else Modifier)
            .padding(vertical = verticalContentPadding)) {
            Box(if (scrollTogether) Modifier else Modifier.weight(1f, fill = false).verticalScroll(scrollState)) {
                content()
            }
            Box(Modifier.fillMaxWidth().padding(top = 12.dp)) { actions() }
        }
    }
}
