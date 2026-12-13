package com.hewei.hukori.ui.design

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier

@Stable
class TopLayerState {
    internal val entries = mutableStateListOf<TopLayerEntry>()
    private var nextId = 0
    internal fun allocateId(): Int = nextId++
}

internal class TopLayerEntry(
    val id: Int,
    content: @Composable BoxScope.() -> Unit,
) {
    var content by mutableStateOf(content)
}

val LocalTopLayer = staticCompositionLocalOf<TopLayerState?> { null }

@Composable
fun TopLayer(content: @Composable BoxScope.() -> Unit) {
    val layer = LocalTopLayer.current
    if (layer == null) {
        Box(modifier = Modifier.fillMaxSize(), content = content)
        return
    }
    val entry = remember(layer) { TopLayerEntry(layer.allocateId(), content) }
    entry.content = content
    DisposableEffect(layer, entry) {
        layer.entries.add(entry)
        onDispose { layer.entries.remove(entry) }
    }
}

@Composable
fun TopLayerHost(
    state: TopLayerState,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier.fillMaxSize()) {
        state.entries.forEach { entry ->
            key(entry.id) { entry.content(this) }
        }
    }
}
