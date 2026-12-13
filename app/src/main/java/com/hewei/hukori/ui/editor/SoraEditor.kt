package com.hewei.hukori.ui.editor

import android.os.Bundle
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.compositeOver
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme
import androidx.compose.ui.viewinterop.AndroidView
import com.hewei.hukori.model.Language
import com.hewei.hukori.model.SourceDiagnostic
import io.github.rosemoe.sora.event.*
import io.github.rosemoe.sora.lang.diagnostic.*
import io.github.rosemoe.sora.widget.CodeEditor
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class AppliedEditor(val language: Language, val preferences: EditorPreferences, val dark: Boolean, val wrap:Boolean, val fontPx: Float)

@Composable
fun SoraEditor(session: EditorSession, editable: Boolean, modifier: Modifier, attached: (CodeEditor?) -> Unit) {
    val node by session.node.collectAsState()
    val preferences by session.preferences.collectAsState()
    val diagnostics by session.diagnostics.collectAsState()
    val fontPx = with(LocalDensity.current) { preferences.textSize.sp.toPx() }
    val longLines by session.hasLongLines.collectAsState()
    val searchHighlight by session.searchHighlight.collectAsState()
    val colors = MiuixTheme.colorScheme
    val dark = colors.background.luminance() < .5f
    AndroidView(modifier = modifier, factory = { context ->
        ScriptCodeEditor(context).apply {
            setText(session.content, true, Bundle())
            isLineNumberEnabled = true
            typefaceText = android.graphics.Typeface.MONOSPACE
            isLigatureEnabled = false
            // Sora's default markStartPos still measures the full line when animation is off.
            cursorAnimator = object : io.github.rosemoe.sora.widget.style.builtin.MoveCursorAnimator(this) {
                override fun markStartPos() { if (isCursorAnimationEnabled) super.markStartPos() }
            }
            props.checkModificationThread = true
            props.autoCompletionOnComposing = false
            props.highlightMatchingDelimiters = true
            props.autoIndent = true
            props.symbolPairAutoCompletion = true
            props.drawSideBlockLine = true
            subscribeEvent(ContentChangeEvent::class.java) { event, _ ->
                if (event.action != ContentChangeEvent.ACTION_SET_NEW_TEXT) {
                    session.refreshLongLines(event.changeStart.line,if(event.action==ContentChangeEvent.ACTION_DELETE)event.changeStart.line else event.changeEnd.line)
                    session.changed()
                    post { if (!isReleased) session.undoState.value = canUndo() to canRedo() }
                }
            }
            subscribeEvent(SelectionChangeEvent::class.java) { event, _ ->
                session.selection = intArrayOf(event.left.line, event.left.column, event.right.line, event.right.column)
                session.position.value = "${event.right.line + 1}:${event.right.column + 1}"
            }
            subscribeEvent(ScrollEvent::class.java) { event, _ -> session.scroll = intArrayOf(event.endX, event.endY) }
            val selection = session.selection.copyOf()
            val scroll = session.scroll.copyOf()
            post {
                if (!isReleased) {
                    setSelectionRegion(selection[0], selection[1], selection[2], selection[3], false)
                    scroller.startScroll(0, 0, scroll[0].coerceIn(0, scrollMaxX), scroll[1].coerceIn(0, scrollMaxY), 0)
                    invalidate()
                }
            }
            session.undoState.value = canUndo() to canRedo()
            attached(this)
        }
    }, update = { editor ->
        editor.isEditable = editable
        editor.isCursorAnimationEnabled = !longLines
        val next = AppliedEditor(node.language, preferences, dark, preferences.wordwrap&&!longLines, fontPx)
        val old = editor.tag as? AppliedEditor
        if (old?.dark != dark) SoraLanguages.theme(editor, dark)
        editor.colorScheme.apply {
            setColor(EditorColorScheme.WHOLE_BACKGROUND, colors.background.toArgb())
            setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, colors.background.toArgb())
            // Sora's native line-number default is the same dark gray in both modes.
            setColor(EditorColorScheme.LINE_NUMBER, colors.onSurfaceVariantSummary.compositeOver(colors.background).toArgb())
            setColor(EditorColorScheme.LINE_NUMBER_CURRENT, colors.onBackground.compositeOver(colors.background).toArgb())
            setColor(EditorColorScheme.LINE_DIVIDER, Color.Transparent.toArgb())
            setColor(EditorColorScheme.SELECTION_INSERT, colors.primary.toArgb())
            setColor(EditorColorScheme.SELECTION_HANDLE, colors.primary.toArgb())
            val matchBg = if (dark) Color(0xFFFFD54F).copy(alpha = 0.30f).toArgb() else Color(0xFFFFEB3B).copy(alpha = 0.45f).toArgb()
            val activeMatchBg = if (dark) Color(0xFFFFB300).copy(alpha = 0.50f).toArgb() else Color(0xFFFFCA28).copy(alpha = 0.72f).toArgb()
            setColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND,
                if (searchHighlight) activeMatchBg else colors.primary.copy(alpha = .22f).toArgb())
            setColor(EditorColorScheme.TEXT_SELECTED, 0)
            setColor(EditorColorScheme.MATCHED_TEXT_BACKGROUND, matchBg)
            setColor(EditorColorScheme.CURRENT_LINE, colors.primary.copy(alpha = .07f).toArgb())
            setColor(EditorColorScheme.TEXT_ACTION_WINDOW_BACKGROUND, colors.surfaceContainer.toArgb())
            setColor(EditorColorScheme.TEXT_ACTION_WINDOW_ICON_COLOR, colors.onSurface.toArgb())
            setColor(EditorColorScheme.LINE_NUMBER_PANEL, colors.surfaceContainer.toArgb())
            setColor(EditorColorScheme.LINE_NUMBER_PANEL_TEXT, colors.onSurface.toArgb())
        }
        if (old?.language != node.language || old.preferences.tabWidth != preferences.tabWidth || old.preferences.useTabs != preferences.useTabs) {
            editor.setEditorLanguage(SoraLanguages.create(node.language, session.isHookExpression, session.completionWords, preferences))
        }
        if (old?.fontPx != fontPx) editor.setTextSizePx(fontPx)
        if (old?.preferences != preferences) {
            editor.tabWidth = preferences.tabWidth
            editor.isLineNumberEnabled = preferences.lineNumbers
            editor.props.stickyScroll = preferences.stickyScroll
            editor.props.showMinimap = preferences.minimap
            editor.setNonPrintablePaintingFlags(if (preferences.whitespace)
                CodeEditor.FLAG_DRAW_WHITESPACE_LEADING or CodeEditor.FLAG_DRAW_WHITESPACE_INNER or
                    CodeEditor.FLAG_DRAW_WHITESPACE_TRAILING or CodeEditor.FLAG_DRAW_LINE_SEPARATOR else 0)
            editor.requestLayout(); editor.invalidate()
        }
        if(old?.wrap!=next.wrap)editor.setWordwrap(next.wrap, false)
        session.undoState.value = editor.canUndo() to editor.canRedo()
        editor.tag = next
        editor.showDiagnostics(diagnostics)
    }, onRelease = { editor ->
        attached(null)
        editor.searcher.stopSearch()
        val selection=session.selection.copyOf();val scroll=session.scroll.copyOf();val position=session.position.value
        // Content belongs to the ViewModel. Detach the View listener before releasing its UI resources.
        editor.setText(null)
        editor.release()
        session.selection=selection;session.scroll=scroll;session.position.value=position
    })
}

fun CodeEditor.navigate(problem: SourceDiagnostic) {
    val line = (problem.line - 1).coerceIn(0, lineCount - 1)
    setSelection(line, (problem.column - 1).coerceIn(0, text.getColumnCount(line)))
    requestFocus()
}

/** One batch/undo step. Empty lines keep their whitespace; strings are never reformatted. */
fun CodeEditor.toggleLineComment(language: Language) {
    val prefix = if (language == Language.SHELL) "#" else "//"
    val first = cursor.leftLine
    val last = if (cursor.isSelected && cursor.rightColumn == 0 && cursor.rightLine > first) cursor.rightLine - 1 else cursor.rightLine
    val rows = (first..last).map { it to text.getLineString(it) }.filter { it.second.isNotBlank() }
    val remove = rows.isNotEmpty() && rows.all { it.second.trimStart().startsWith(prefix) }
    text.beginBatchEdit()
    try {
        for ((line, source) in rows.asReversed()) {
            val column = source.indexOfFirst { !it.isWhitespace() }
            if (remove) {
                val length = prefix.length + if (source.getOrNull(column + prefix.length) == ' ') 1 else 0
                text.delete(line, column, line, column + length)
            } else text.insert(line, column, "$prefix ")
        }
    } finally { text.endBatchEdit() }
}

private class ScriptCodeEditor(context: android.content.Context) : CodeEditor(context) {
    private var problems: List<SourceDiagnostic> = emptyList()
    init {
        registerDiagnosticProvider { container ->
            val editor = this
            container.apply {
            problems.forEachIndexed { index, problem ->
                val line = (problem.line - 1).coerceIn(0, editor.lineCount - 1)
                val column = (problem.column - 1).coerceIn(0, editor.text.getColumnCount(line))
                val start = editor.text.getCharIndex(line, column)
                addDiagnostic(DiagnosticRegion(start, (start + 1).coerceAtMost(editor.text.length),
                    if (problem.warning) DiagnosticRegion.SEVERITY_WARNING else DiagnosticRegion.SEVERITY_ERROR,
                    index.toLong(), DiagnosticDetail(problem.message)))
            }
            }
        }
    }
    fun showDiagnostics(next: List<SourceDiagnostic>) {
        if (problems === next) return
        problems = next
        invalidateDiagnostics()
    }
}
