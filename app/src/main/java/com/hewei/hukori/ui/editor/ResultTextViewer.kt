package com.hewei.hukori.ui.editor

import android.content.Context
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.ViewModel
import com.hewei.hukori.ui.ResultDocumentBlock
import io.github.rosemoe.sora.event.*
import io.github.rosemoe.sora.lang.styling.MappedSpans
import io.github.rosemoe.sora.lang.styling.Styles
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.lang.styling.inlayHint.InlayHintProvider
import io.github.rosemoe.sora.lang.styling.inlayHint.TextInlayHint
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.component.EditorTextActionWindow
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** A result document has no script language, autosave, undo history or runtime session. */
internal class ResultViewerState : ViewModel() {
    var text by mutableStateOf("")
    var blocks by mutableStateOf<List<ResultDocumentBlock>>(emptyList())
    var selecting by mutableStateOf(false)
    var selection = intArrayOf(0, 0, 0, 0)
    var scroll = intArrayOf(0, 0)
    var jumpToLine by mutableStateOf<Pair<Int, Long>?>(null)
    var selectAllSignal by mutableLongStateOf(0L)
    private var hasFullDocument = false
    fun accept(value: String, complete: Boolean, force: Boolean = false, documentBlocks: List<ResultDocumentBlock> = blocks) {
        // Late details never replace an active selection, and summaries never downgrade a retained full document.
        if (force || (!selecting && (complete || !hasFullDocument))) {
            if (text != value) text = value
            if (blocks != documentBlocks) blocks = documentBlocks
            hasFullDocument = complete
        }
    }
    fun reset() {
        text = ""
        blocks = emptyList()
        selecting = false
        selection = intArrayOf(0, 0, 0, 0)
        scroll = intArrayOf(0, 0)
        jumpToLine = null
        hasFullDocument = false
    }
    fun requestScrollToLine(line: Int) {
        jumpToLine = line.coerceAtLeast(0) to System.nanoTime()
    }
    fun requestSelectAll() {
        selectAllSignal = System.nanoTime()
    }
}

@Composable internal fun ResultTextViewer(state: ResultViewerState, modifier: Modifier = Modifier, onDocumentDrawn: ((Long) -> Unit)? = null) {
    val colors = MiuixTheme.colorScheme
    val fontPx = with(LocalDensity.current) { 14.sp.toPx() }
    AndroidView(modifier = modifier, factory = { context ->
        ResultCodeEditor(context, state).apply {
            isEditable = false
            isUndoEnabled = false
            isLineNumberEnabled = true
            isHighlightCurrentLine = false
            isHighlightCurrentBlock = false
            isCursorAnimationEnabled = false
            cursorAnimator = object : io.github.rosemoe.sora.widget.style.builtin.MoveCursorAnimator(this) {
                override fun markStartPos() { if (isCursorAnimationEnabled) super.markStartPos() }
            }
            typefaceText = android.graphics.Typeface.MONOSPACE
            setTextSize(14f)
            setLineSpacing(0f, 1.15f)
            setWordwrap(true, false)
            props.stickyScroll = false
            props.showMinimap = false
            props.adjustToSelectionOnResize = false
            props.dragSelectAfterLongPress = true
            props.reselectOnLongPress = true
            subscribeEvent(SelectionChangeEvent::class.java) { _, _ ->
                if (!restoring && !isReleased) {
                    state.selection = intArrayOf(cursor.leftLine, cursor.leftColumn, cursor.rightLine, cursor.rightColumn)
                    state.selecting = cursor.isSelected
                }
            }
            subscribeEvent(ScrollEvent::class.java) { event, _ -> if (!restoring && !isReleased) state.scroll = intArrayOf(event.endX, event.endY) }
        }
    }, update = { editor ->
        editor.onDocumentDrawn = onDocumentDrawn
        if (editor.textSizePx != fontPx) editor.setTextSizePx(fontPx)
        editor.bindDocument()
        editor.applySectionDecorations()
        editor.ensureSelectionEnabled()
        editor.applyPendingCommands()
        editor.colorScheme.apply {
            setColor(EditorColorScheme.WHOLE_BACKGROUND, colors.background.toArgb())
            setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, colors.background.toArgb())
            setColor(EditorColorScheme.LINE_DIVIDER, Color.Transparent.toArgb())
            setColor(EditorColorScheme.TEXT_NORMAL, colors.onSurface.toArgb())
            setColor(EditorColorScheme.TEXT_SELECTED, colors.onSurface.toArgb())
            setColor(EditorColorScheme.PROBLEM_ERROR, colors.error.toArgb())
            setColor(EditorColorScheme.TEXT_INLAY_HINT_FOREGROUND, colors.primary.toArgb())
            setColor(EditorColorScheme.TEXT_INLAY_HINT_BACKGROUND, colors.surfaceContainer.toArgb())
            setColor(EditorColorScheme.TEXT_ACTION_WINDOW_BACKGROUND, colors.surfaceContainer.toArgb())
            setColor(EditorColorScheme.TEXT_ACTION_WINDOW_ICON_COLOR, colors.onSurface.toArgb())
            setColor(EditorColorScheme.LINE_NUMBER_PANEL, colors.surfaceContainer.toArgb())
            setColor(EditorColorScheme.LINE_NUMBER_PANEL_TEXT, colors.onSurface.toArgb())
            setColor(EditorColorScheme.LINE_NUMBER, colors.onSurfaceVariantSummary.toArgb())
            setColor(EditorColorScheme.LINE_NUMBER_CURRENT, colors.onSurfaceVariantSummary.toArgb())
            setColor(EditorColorScheme.CURRENT_LINE, Color.Transparent.toArgb())
            setColor(EditorColorScheme.SELECTION_INSERT, Color.Transparent.toArgb())
            setColor(EditorColorScheme.SELECTION_HANDLE, colors.primary.toArgb())
            setColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND, colors.primary.copy(alpha = .22f).toArgb())
            setColor(EditorColorScheme.SCROLL_BAR_THUMB, colors.onSurfaceVariantSummary.copy(alpha = .4f).toArgb())
        }
    }, onRelease = { it.release() })
}

internal class ResultCodeEditor(context: Context, private val state: ResultViewerState) : CodeEditor(context) {
    var restoring = true
    var onDocumentDrawn: ((Long) -> Unit)? = null
    private var reportedDocument: String? = null
    private var bound: String? = null
    private var styledBlocks: List<ResultDocumentBlock>? = null
    private var selectionConfigured = false
    private var handledJumpStamp = 0L
    private var handledSelectAllStamp = 0L
    private var layoutReady = false
    private var restoreSelection: IntArray? = null
    private var restoreScroll: IntArray? = null

    init {
        registerInlayHintProvider(InlayHintProvider { container ->
            val maxLine = lineCount - 1
            if (maxLine < 0) return@InlayHintProvider
            state.blocks.forEach { block ->
                if (block.startLine in 0..maxLine) {
                    val heading = when (block.kind) {
                        "log" -> "日志"
                        "error" -> "错误"
                        else -> "输出 / ${block.label}"
                    }
                    container.add(TextInlayHint(block.startLine, 0, heading))
                }
            }
        })
        subscribeEvent(LayoutStateChangeEvent::class.java) { event, _ ->
            layoutReady = !event.isLayoutBusy
            if (layoutReady) post { restorePosition() }
        }
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> post { restorePosition() } }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val observer = onDocumentDrawn ?: return
        val document = bound ?: return
        if (restoring || !layoutReady || document == reportedDocument || !isShown ||
            !getGlobalVisibleRect(android.graphics.Rect())) return
        val drawnAt = android.os.SystemClock.elapsedRealtimeNanos()
        reportedDocument = document
        post { if (!isReleased && bound == document) observer(drawnAt) }
    }

    fun bindDocument() {
        if (bound == state.text) return
        restoring = true
        restoreSelection = state.selection.copyOf()
        restoreScroll = state.scroll.copyOf()
        layoutReady = false
        val document = state.text
        bound = document
        // Avoid expensive wrapped layout/cursor measurements for very long single-line output.
        var column = 0
        val longLine = document.any { char -> column = if (char == '\n' || char == '\r') 0 else column + 1; column > 4096 }
        setWordwrap(!longLine, false)
        setText(document)
        styledBlocks = null
        post { restorePosition() }
    }

    fun applySectionDecorations() {
        val blocks = state.blocks
        if (styledBlocks == blocks) return
        styledBlocks = blocks
        if (isReleased || lineCount <= 0) return
        val errorLines = HashSet<Int>()
        blocks.forEach { block ->
            if (block.kind == "error") {
                for (line in block.startLine..block.endLine) errorLines += line
            }
        }
        val builder = MappedSpans.Builder(lineCount)
        val normalStyle = TextStyle.makeStyle(EditorColorScheme.TEXT_NORMAL)
        val errorStyle = TextStyle.makeStyle(EditorColorScheme.PROBLEM_ERROR)
        for (line in 0 until lineCount) {
            builder.addIfNeeded(line, 0, if (line in errorLines) errorStyle else normalStyle)
        }
        builder.determine(lineCount)
        val styles = Styles(builder.build())
        styles.finishBuilding()
        setStyles(styles)
        invalidateInlayHints()
    }

    private fun restorePosition() {
        val selection = restoreSelection ?: return
        val scroll = restoreScroll ?: return
        // Sora computes wrapped rows asynchronously. Restoring before layout completion clamps Y to zero.
        if (isReleased || !layoutReady || width == 0 || height == 0) return
        val pendingJump = state.jumpToLine?.takeIf { it.second != handledJumpStamp }
        if (pendingJump != null) {
            handledJumpStamp = pendingJump.second
            restoreSelection = null
            restoreScroll = null
            restoring = false
            if (lineCount > 0) jumpToLine(pendingJump.first.coerceIn(0, lineCount - 1))
            invalidate()
            return
        }
        val left = selection[0].coerceIn(0, lineCount - 1)
        val right = selection[2].coerceIn(left, lineCount - 1)
        setSelectionRegion(left, selection[1].coerceIn(0, text.getColumnCount(left)),
            right, selection[3].coerceIn(0, text.getColumnCount(right)), false)
        val x = scroll[0].coerceIn(0, scrollMaxX)
        val y = scroll[1].coerceIn(0, scrollMaxY)
        scroller.startScroll(0, 0, x, y, 0)
        scroller.abortAnimation()
        restoreSelection = null; restoreScroll = null
        state.scroll = intArrayOf(x, y)
        restoring = false
        invalidate()
    }

    fun ensureSelectionEnabled() {
        if (selectionConfigured) return
        selectionConfigured = true
        getComponent(EditorTextActionWindow::class.java).isEnabled = true
        isFocusable = true
        isFocusableInTouchMode = true
        contentDescription = "运行结果，长按可选择复制"
        invalidate()
    }

    fun applyPendingCommands() {
        val jump = state.jumpToLine
        if (!restoring && jump != null && jump.second != handledJumpStamp && lineCount > 0) {
            handledJumpStamp = jump.second
            val targetLine = jump.first.coerceIn(0, lineCount - 1)
            post {
                if (!isReleased && lineCount > 0) {
                    jumpToLine(targetLine.coerceIn(0, lineCount - 1))
                }
            }
        }
        val selectAllStamp = state.selectAllSignal
        if (selectAllStamp != 0L && selectAllStamp != handledSelectAllStamp && text.length > 0) {
            handledSelectAllStamp = selectAllStamp
            post {
                if (!isReleased && text.length > 0) {
                    requestFocus()
                    selectAll()
                }
            }
        }
    }

    override fun copyText(shouldCopyLine: Boolean) {
        if (cursor.isSelected) copyTextToClipboard(state.text, cursor.left, cursor.right)
        else if (shouldCopyLine) {
            val start = text.getCharIndex(cursor.leftLine, 0)
            val end = if (cursor.leftLine + 1 < lineCount) text.getCharIndex(cursor.leftLine + 1, 0) else state.text.length
            copyTextToClipboard(state.text, start, end)
        }
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // Selection/navigation and copy are allowed. No shortcut can mutate a result.
        if (event.isCtrlPressed && keyCode in listOf(KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_Y)) return true
        return super.onKeyDown(keyCode, event)
    }
    override fun createAccessibilityNodeInfo(): AccessibilityNodeInfo = super.createAccessibilityNodeInfo().apply {
        isEditable = false
        isLongClickable = true
        removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CUT)
        removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE)
        removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT)
        addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_SELECTION)
    }
    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (action in listOf(AccessibilityNodeInfo.ACTION_CUT, AccessibilityNodeInfo.ACTION_PASTE, AccessibilityNodeInfo.ACTION_SET_TEXT)) return false
        if (action == AccessibilityNodeInfo.ACTION_SET_SELECTION) {
            if (arguments == null) return false
            val start = arguments.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, -1)
            val end = arguments.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, -1)
            if (start !in 0..text.length || end !in start..text.length) return false
            val a = text.indexer.getCharPosition(start); val b = text.indexer.getCharPosition(end)
            setSelectionRegion(a.line, a.column, b.line, b.column, false)
            return true
        }
        return super.performAccessibilityAction(action, arguments)
    }
}
