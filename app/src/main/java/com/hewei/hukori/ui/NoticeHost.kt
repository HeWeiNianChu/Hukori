package com.hewei.hukori.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import com.hewei.hukori.ui.design.HukoriUndoCapsuleHost
import com.hewei.hukori.ui.design.HukoriUndoController
import com.hewei.hukori.ui.design.LocalHukoriUndo
import com.hewei.hukori.ui.design.LocalTopLayer
import com.hewei.hukori.ui.design.TopLayer
import top.yukonga.miuix.kmp.basic.SnackbarDuration
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.Snackbar
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.SnackbarResult
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

private val LocalNoticeObstructions = staticCompositionLocalOf<MutableMap<Any,Int>?> { null }

/** Register real visible chrome, never a guessed offset belonging to a different page. */
@Composable internal fun Modifier.noticeObstruction(): Modifier {
    val obstructions=LocalNoticeObstructions.current
    val token=remember { Any() }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active=LocalPageActive.current && lifecycle==Lifecycle.State.RESUMED
    val windowHeight=LocalWindowInfo.current.containerSize.height
    var inset by remember { mutableIntStateOf(0) }
    // Read during composition: a SideEffect-only read would never observe keyboard/layout moves.
    val visibleInset = if(active) inset else 0
    SideEffect { if(visibleInset>0)obstructions?.set(token,visibleInset) else obstructions?.remove(token) }
    DisposableEffect(obstructions,token) { onDispose {obstructions?.remove(token)} }
    return onGloballyPositioned { inset=(windowHeight-it.boundsInWindow().top.roundToInt()).coerceAtLeast(0) }
}

@Composable internal fun NoticeHost(
    notice: MutableStateFlow<String>,
    events: Flow<NoticeEvent>? = null,
    content: @Composable () -> Unit,
) {
    val obstructions=remember { mutableStateMapOf<Any,Int>() }
    val snackbar=remember { SnackbarHostState() }
    val undoController=remember { HukoriUndoController() }
    val queue = remember { Channel<NoticeEvent>(Channel.BUFFERED) }
    val legacyIds = remember { AtomicLong(0L) }
    LaunchedEffect(notice) {
        notice.collect { message ->
            if (message.isNotBlank()) {
                notice.compareAndSet(message, "")
                queue.trySend(NoticeEvent(id = -legacyIds.incrementAndGet(), message = message))
            }
        }
    }
    LaunchedEffect(events) {
        events?.collect { event ->
            if (event.message.isNotBlank()) {
                queue.trySend(event)
            }
        }
    }
    LaunchedEffect(snackbar, queue) {
        for (event in queue) {
            val result = snackbar.showSnackbar(
                message = event.message,
                actionLabel = event.actionLabel,
                duration = if (event.actionLabel != null) SnackbarDuration.Long else SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) {
                event.onAction?.invoke()
            }
        }
    }
    val density=LocalDensity.current
    val base=WindowInsets.safeDrawing.union(WindowInsets.ime).getBottom(density)
    val bottom=with(density) {maxOf(base,obstructions.values.maxOrNull() ?: 0).toDp()}+12.dp
    val undoVisible = undoController.current != null
    val measuredUndoDp = with(density) { undoController.measuredHeightPx.toDp() }
    val targetUndoAvoidance = if (undoVisible) (if (measuredUndoDp > 0.dp) measuredUndoDp else 56.dp) + 12.dp else 0.dp
    val snackbarExtraBottom by animateDpAsState(targetUndoAvoidance, label = "snackbarUndoAvoidance")
    CompositionLocalProvider(
        LocalNoticeObstructions provides obstructions,
        LocalHukoriUndo provides undoController,
    ) {
        Box(Modifier.fillMaxSize().semantics {testTagsAsResourceId=true}) {
            content()
            SnackbarHost(snackbar,Modifier.align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .padding(horizontal = 12.dp)
                .padding(bottom=bottom + snackbarExtraBottom).testTag("hukori_notice")) { data ->
                    Snackbar(data, Modifier.testTag("hukori_notice_content"))
                }
            TopLayer {
                HukoriUndoCapsuleHost(
                    controller = undoController,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                        .padding(bottom = bottom),
                )
            }
        }
    }
}
