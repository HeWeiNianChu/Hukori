package com.hewei.hukori.hook

import android.text.Editable
import android.text.Selection
import android.view.ActionMode
import android.widget.TextView
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.text.BreakIterator

/** Borrows the focused TextView's editor; prepares all members before changing selection. */
internal class TextSelectionBindings {
    private val members = SystemBarMembers(TextView::class.java.classLoader!!)
    private val editor = members.field("android.widget.TextView", "mEditor", "android.widget.Editor")
    private val mode = members.field("android.widget.Editor", "mTextActionMode", "android.view.ActionMode")
    private val start = members.optional("android.widget.Editor", "startActionModeInternal", "boolean", "int")
        ?: members.optional("android.widget.Editor", "startSelectionActionModeInternal", "boolean")
        ?: throw CapabilityUnavailable("目标文本控件的选择模式入口未匹配")
    private val stop = members.method("android.widget.Editor", "stopTextActionMode", "void")

    fun execute(view: TextView, selecting: Boolean) {
        val content = view.text as? Editable ?: throw CapabilityUnavailable("目标文本控件不可编辑")
        val owner = editor.get(view) ?: throw CapabilityUnavailable("目标文本控件尚无编辑器")
        check(view.isFocused && view.hasWindowFocus() && view.isAttachedToWindow) { "目标文本控件已失去焦点" }
        if (!selecting) {
            stop.invoke(owner)
            val end = view.selectionEnd.coerceIn(0, content.length)
            Selection.setSelection(content, end)
            check(mode.get(owner) == null && view.selectionStart == view.selectionEnd) { "目标拒绝结束选择模式" }
            return
        }
        if (mode.get(owner) is ActionMode && view.hasSelection()) return
        val beforeStart = view.selectionStart
        val beforeEnd = view.selectionEnd
        require(content.isNotEmpty() && beforeStart >= 0 && beforeEnd >= 0) { "输入框没有可选择的文本或光标" }
        if (!view.hasSelection()) {
            val range = wordAt(content.toString(), beforeEnd, view.textLocale)
            Selection.setSelection(content, range.first, range.last + 1)
        }
        if (mode.get(owner) != null) {
            val start = view.selectionStart; val end = view.selectionEnd
            stop.invoke(owner)
            Selection.setSelection(content, start, end)
        }
        // AOSP Editor.TextActionMode.SELECTION is 0; this overload is validated at preparation.
        val accepted = if (start.parameterCount == 0) start.invoke(owner) else start.invoke(owner, 0)
        if (accepted != true || mode.get(owner) !is ActionMode) {
            // No action mode was created. Restore only the selection we changed in this call.
            if (mode.get(owner) == null && beforeStart == beforeEnd) Selection.setSelection(content, beforeStart, beforeEnd)
            throw CapabilityUnavailable("目标未接受选择模式（窗口、输入法或应用回调限制）")
        }
    }

    companion object {
        internal fun wordAt(text: String, cursor: Int, locale: java.util.Locale): IntRange {
            require(text.isNotEmpty() && cursor in 0..text.length)
            // Use the caret, never Editor's stale last-touch coordinates. Keep surrogate pairs intact.
            val probe = if (cursor == text.length) text.offsetByCodePoints(cursor, -1) else cursor.let {
                if (it > 0 && Character.isLowSurrogate(text[it]) && Character.isHighSurrogate(text[it - 1])) it - 1 else it
            }
            val words = BreakIterator.getWordInstance(locale).apply { setText(text) }
            val end = words.following(probe).let { if (it == BreakIterator.DONE) text.length else it }
            val start = words.previous().let { if (it == BreakIterator.DONE) 0 else it }
            if (text.substring(start, end).codePoints().anyMatch(Character::isLetterOrDigit)) return start until end
            val chars = BreakIterator.getCharacterInstance(locale).apply { setText(text) }
            val charEnd = chars.following(probe).let { if (it == BreakIterator.DONE) text.length else it }
            val charStart = chars.previous().let { if (it == BreakIterator.DONE) 0 else it }
            return charStart until charEnd
        }
    }
}
