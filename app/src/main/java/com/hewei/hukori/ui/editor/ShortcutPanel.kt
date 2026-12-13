package com.hewei.hukori.ui.editor

import com.hewei.hukori.ui.design.AppSymbols

import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.runtime.*
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import com.hewei.hukori.ui.icons.IconRegistry
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.ui.zIndex
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal val ShortcutRowHeight = 42.dp

fun EditorShortcut.icon(): ImageVector? = when (this) {
    EditorShortcut.UNDO -> AppSymbols.Undo
    EditorShortcut.REDO -> AppSymbols.Redo
    EditorShortcut.SEARCH -> AppSymbols.Search
    EditorShortcut.SNIPPETS -> IconRegistry.resolve("tabler:code-dots")
    EditorShortcut.UNINDENT -> IconRegistry.resolve("material:FormatIndentDecrease")
    else -> null
}
internal fun EditorShortcut.shortLabel() = when (this) {
    EditorShortcut.INDENT -> "Tab"
    EditorShortcut.PREVIOUS_PLACEHOLDER -> "上一项"
    EditorShortcut.NEXT_PLACEHOLDER -> "下一项"
    else -> title
}

@Composable internal fun ShortcutContent(label: String, icon: ImageVector?, text: String, enabled: Boolean = true,
    character: Boolean = false, rotation: Float = 0f) {
    val colors = MiuixTheme.colorScheme
    val tint = if (enabled) colors.onSurface else colors.disabledOnSecondaryVariant
    if (icon != null) Icon(icon, null, Modifier.size(22.dp).rotate(rotation), tint = tint)
    else Text(text, color = tint, fontSize = when { text == "Aa" -> 20.sp; character -> 18.sp; text == "Tab" -> 16.sp; else -> 14.sp },
        fontFamily = if (character || text == "Tab") FontFamily.Monospace else FontFamily.Default,
        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 3.dp))
}

@Composable
internal fun ShortcutCell(label: String, icon: ImageVector? = null, text: String = label,
    enabled: Boolean = true, selected: Boolean = false, modifier: Modifier = Modifier,
    character: Boolean = false, tooltip: Boolean = true, rotation: Float = 0f, height: Dp = 48.dp, width: Dp = 48.dp, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val keyboardPressed by interaction.collectIsPressedAsState()
    var touchPressed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var release by remember { mutableStateOf<Job?>(null) }
    val colors = MiuixTheme.colorScheme
    val context = LocalContext.current
    val feedback = Modifier.pointerInput(enabled) {
        if (!enabled) return@pointerInput
        try {
            awaitPointerEventScope {
                while (true) {
                    val down = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.pressed && !it.previousPressed } ?: continue
                    release?.cancel(); touchPressed = true
                    val started = down.uptimeMillis
                    val origin = down.position
                    var cancelled = false
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Final)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if ((change.position - origin).getDistance() > viewConfiguration.touchSlop) {
                            cancelled = true; touchPressed = false
                        }
                        if (!change.pressed) {
                            if (!cancelled) release = scope.launch {
                                delay((100L - (change.uptimeMillis - started)).coerceAtLeast(0)); touchPressed = false
                            }
                            break
                        }
                    }
                }
            }
        } finally { release?.cancel(); touchPressed = false }
    }
    val click = if (tooltip) Modifier.combinedClickable(enabled = enabled, interactionSource = interaction, indication = null,
        onClick = onClick, onLongClick = { Toast.makeText(context, label, Toast.LENGTH_SHORT).show() })
        else Modifier.clickable(enabled = enabled, interactionSource = interaction, indication = null, onClick = onClick)
    Box(modifier.width(if (character) (text.codePointCount(0, text.length) * 10 + 16).coerceIn(44, 100).dp else width).height(height)
        .drawBehind {
            if (enabled && (selected || keyboardPressed || touchPressed)) {
                val inset = 3.dp.toPx()
                val r = 10.dp.toPx()
                drawRoundRect(
                    color = colors.secondaryContainer,
                    topLeft = Offset(inset, inset),
                    size = Size((size.width - inset * 2).coerceAtLeast(0f), (size.height - inset * 2).coerceAtLeast(0f)),
                    cornerRadius = CornerRadius(r, r),
                )
            }
        }.then(feedback).then(click)
        .semantics(mergeDescendants = true) { contentDescription = label; role = Role.Button; if (!enabled) disabled(); if (selected) this.selected = true }, contentAlignment = Alignment.Center) {
        ShortcutContent(label, icon, text, enabled, character, rotation)
    }
}

/** The preview and live toolbar share their geometry and stable item IDs. */
@Composable
internal fun ShortcutGrid(items: List<String>, rows: Int, modifier: Modifier = Modifier,
    onMove: ((String, String) -> Unit)? = null, revealItem: String? = null, content: @Composable (String, Modifier) -> Unit) {
    val state = rememberLazyGridState()
    LaunchedEffect(revealItem) {
        val index = items.indexOf(revealItem)
        if (index >= 0) state.animateScrollToItem(index)
    }
    val currentMove by rememberUpdatedState(onMove)
    var dragged by remember { mutableStateOf<String?>(null) }
    var pointer by remember { mutableStateOf(Offset.Zero) }
    val threshold = with(LocalDensity.current) { 32.dp.toPx() }
    fun reorder() {
        val id = dragged ?: return
        state.layoutInfo.visibleItemsInfo.firstOrNull { item ->
            item.key != id && pointer.x >= item.offset.x && pointer.x < item.offset.x + item.size.width &&
                pointer.y >= item.offset.y && pointer.y < item.offset.y + item.size.height
        }?.let { currentMove?.invoke(id, it.key as String) }
    }
    LaunchedEffect(dragged) {
        while (dragged != null) {
            val width = state.layoutInfo.viewportSize.width
            val delta = when { pointer.x < threshold -> -12f; pointer.x > width - threshold -> 12f; else -> 0f }
            if (delta != 0f) { state.scrollBy(delta); reorder() }
            delay(16)
        }
    }
    val dragModifier = if (onMove == null) Modifier else Modifier.pointerInput(state) {
        detectDragGesturesAfterLongPress(onDragStart = { point ->
            state.layoutInfo.visibleItemsInfo.firstOrNull { item ->
                point.x >= item.offset.x && point.x < item.offset.x + item.size.width &&
                    point.y >= item.offset.y && point.y < item.offset.y + item.size.height
            }?.let { dragged = it.key as String; pointer = point }
        }, onDragEnd = { dragged = null }, onDragCancel = { dragged = null }) { change, amount ->
            if (dragged != null) { change.consume(); pointer = change.position; reorder() }
        }
    }
    val visibleRows = rows.coerceIn(1, items.size.coerceAtLeast(1))
    val fadeColor = MiuixTheme.colorScheme.surfaceContainer
    val canScrollLeft by remember { derivedStateOf { state.canScrollBackward } }
    val canScrollRight by remember { derivedStateOf { state.canScrollForward } }
    LazyHorizontalGrid(rows = GridCells.Fixed(visibleRows), state = state,
        modifier = modifier
            .fillMaxWidth()
            .height(if (items.isEmpty()) 0.dp else ShortcutRowHeight * visibleRows)
            .drawWithContent {
                drawContent()
                val fadeWidth = 22.dp.toPx()
                if (canScrollLeft) {
                    drawRect(
                        brush = Brush.horizontalGradient(listOf(fadeColor, fadeColor.copy(alpha = 0f)), startX = 0f, endX = fadeWidth),
                        topLeft = Offset.Zero,
                        size = Size(fadeWidth, size.height),
                    )
                }
                if (canScrollRight) {
                    drawRect(
                        brush = Brush.horizontalGradient(listOf(fadeColor.copy(alpha = 0f), fadeColor), startX = size.width - fadeWidth, endX = size.width),
                        topLeft = Offset(size.width - fadeWidth, 0f),
                        size = Size(fadeWidth, size.height),
                    )
                }
            }
            .then(dragModifier),
        userScrollEnabled = dragged == null) {
        items(items, key = { it }) { id ->
            val itemModifier = Modifier.zIndex(if (dragged == id) 1f else 0f).graphicsLayer {
                if (dragged == id) state.layoutInfo.visibleItemsInfo.firstOrNull { it.key == id }?.let {
                    translationX = pointer.x - it.offset.x - it.size.width / 2
                    translationY = pointer.y - it.offset.y - it.size.height / 2
                    scaleX = 1.1f; scaleY = 1.1f
                }
            }.semantics {
                if (onMove != null) customActions = listOf(
                    CustomAccessibilityAction("前移") { items.getOrNull(items.indexOf(id) - 1)?.let { currentMove?.invoke(id, it) }; true },
                    CustomAccessibilityAction("后移") { items.getOrNull(items.indexOf(id) + 1)?.let { currentMove?.invoke(id, it) }; true })
            }
            content(id, itemModifier)
        }
    }
}
