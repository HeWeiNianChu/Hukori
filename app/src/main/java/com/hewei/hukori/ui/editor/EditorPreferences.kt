package com.hewei.hukori.ui.editor

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Device-wide editing preferences; no rule/runtime fields belong here. */
data class EditorPreferences(
    val textSize: Int = 15, val tabWidth: Int = 4, val useTabs: Boolean = false,
    val wordwrap: Boolean = true, val whitespace: Boolean = false,
    val stickyScroll: Boolean = true, val minimap: Boolean = false,
    val lineNumbers: Boolean = true,
) {
    fun resetTypography() = copy(textSize = 15, tabWidth = 4, useTabs = false)
    fun resetDisplay() = copy(wordwrap = true, whitespace = false, stickyScroll = true, minimap = false, lineNumbers = true)
}

enum class EditorShortcut(val title: String) {
    UNDO("撤销"), REDO("重做"), SEARCH("查找"), GOTO("跳转"), COMMENT("注释"),
    SNIPPETS("代码片段"), COMPLETION("补全"), INDENT("缩进"), UNINDENT("退缩进"),
    PREVIOUS_PLACEHOLDER("上个占位"), NEXT_PLACEHOLDER("下个占位")
}
val DefaultEditorSymbols = listOf("=", "{", "}", "(", ")", "[", "]", ";", "'", "\"", ":", ",", ".", "+", "-", "/", "*", "!", "<", ">", "&", "|", "_", "$", "\\")

data class ShortcutLayout(
    val actionRows: Int = 1,
    val characterRows: Int = 1,
    val actions: List<String> = EditorShortcut.entries.map { it.name },
    val characters: List<String> = DefaultEditorSymbols,
    val showActions: Boolean = true,
    val showCharacters: Boolean = true,
    val hiddenActions: Set<String> = emptySet(),
    val hiddenCharacters: Set<String> = emptySet(),
) {
    fun normalized() = copy(actionRows = actionRows.coerceIn(1, 3), characterRows = characterRows.coerceIn(1, 3),
        actions = normalizeOrder(actions, EditorShortcut.entries.map { it.name }),
        characters = characters.filter { shortcutCharacterError(it) == null }.distinct(),
        hiddenActions = hiddenActions.intersect(EditorShortcut.entries.map { it.name }.toSet()),
        hiddenCharacters = hiddenCharacters.intersect(characters.toSet()))
    val visibleActions get() = if (showActions) actions.filterNot(hiddenActions::contains) else emptyList()
    val visibleCharacters get() = if (showCharacters) characters.filterNot(hiddenCharacters::contains) else emptyList()
    fun replaceCharacter(original: String?, value: String) = copy(
        characters = if (original == null) characters + value else characters.map { if (it == original) value else it },
        hiddenCharacters = if (original in hiddenCharacters) hiddenCharacters - original!! + value else hiddenCharacters,
    )
    fun resetArrangement() = copy(actionRows = 1, characterRows = 1,
        showActions = true, showCharacters = true, hiddenActions = emptySet(), hiddenCharacters = emptySet(),
        actions = EditorShortcut.entries.map { it.name },
        characters = DefaultEditorSymbols.filter { it in characters } + characters.filterNot { it in DefaultEditorSymbols })
}

/** Strings are stored verbatim; the separator is excluded along with all other controls. */
internal fun shortcutCharacterError(value: String, existing: List<String> = emptyList(), original: String? = null): String? = when {
    value.isBlank() -> "请输入字符或短字符串"
    value.codePointCount(0, value.length) !in 1..8 -> "最多输入 8 个字符"
    value.codePoints().anyMatch { Character.isISOControl(it) || it == 0x2028 || it == 0x2029 || it in 0xD800..0xDFFF } -> "不能包含换行或控制字符"
    value != original && value in existing -> "已存在相同字符"
    else -> null

}
internal fun normalizeOrder(order: List<String>, defaults: List<String>) =
    order.filter { it in defaults }.distinct().let { it + defaults.filterNot(it::contains) }
internal fun moveShortcut(items: List<String>, from: String, to: String): List<String> {
    val start = items.indexOf(from); val end = items.indexOf(to)
    if (start < 0 || end < 0 || start == end) return items
    return items.toMutableList().apply { add(end, removeAt(start)) }
}

class EditorPreferencesStore private constructor(context: Context) {
    private val disk = context.getSharedPreferences("hukori-editor", Context.MODE_PRIVATE)
    private val mutablePreferences = MutableStateFlow(readPreferences())
    private val mutableLayout = MutableStateFlow(readLayout())
    val preferences = mutablePreferences.asStateFlow()
    val layout = mutableLayout.asStateFlow()
    private var previewingPreferences = false
    private var previewingLayout = false
    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key in setOf("size", "tab", "tabs", "wrap", "whitespace", "sticky", "minimap", "lineNumbers") && !previewingPreferences)
            mutablePreferences.value = readPreferences()
        if (key in setOf("actionRows", "characterRows", "actionOrder", "characterOrder", "showActions", "showCharacters", "hiddenActions", "hiddenCharacters") && !previewingLayout)
            mutableLayout.value = readLayout()
    }
    init { disk.registerOnSharedPreferenceChangeListener(listener) }
    private fun readPreferences() = EditorPreferences(
        disk.getInt("size", 15).coerceIn(10, 28), disk.getInt("tab", 4).coerceIn(2, 8),
        disk.getBoolean("tabs", false), disk.getBoolean("wrap", true),
        disk.getBoolean("whitespace", false), disk.getBoolean("sticky", true),
        disk.getBoolean("minimap", false), disk.getBoolean("lineNumbers", true))
    private fun readLayout() = ShortcutLayout(
        disk.getInt("actionRows", 1), disk.getInt("characterRows", 1),
        disk.getString("actionOrder", null)?.split('\u001f') ?: EditorShortcut.entries.map { it.name },
        disk.getString("characterOrder", null)?.split('\u001f') ?: DefaultEditorSymbols,
        disk.getBoolean("showActions", true), disk.getBoolean("showCharacters", true),
        disk.getStringSet("hiddenActions", emptySet()).orEmpty().toSet(),
        disk.getStringSet("hiddenCharacters", emptySet()).orEmpty().toSet()).normalized()
    fun preview(value: EditorPreferences) { previewingPreferences = true; mutablePreferences.value = value }
    fun previewLayout(value: ShortcutLayout) { previewingLayout = true; mutableLayout.value = value.normalized() }
    fun update(value: EditorPreferences) {
        previewingPreferences = false
        val next = value.copy(textSize = value.textSize.coerceIn(10, 28), tabWidth = value.tabWidth.coerceIn(2, 8))
        mutablePreferences.value = next
        disk.edit().putInt("size", next.textSize).putInt("tab", next.tabWidth).putBoolean("tabs", next.useTabs)
            .putBoolean("wrap", next.wordwrap).putBoolean("whitespace", next.whitespace)
            .putBoolean("sticky", next.stickyScroll).putBoolean("minimap", next.minimap)
            .putBoolean("lineNumbers", next.lineNumbers).apply()
    }
    fun updateLayout(value: ShortcutLayout) {
        previewingLayout = false
        val next = value.normalized(); mutableLayout.value = next
        disk.edit().putInt("actionRows", next.actionRows).putInt("characterRows", next.characterRows)
            .putString("actionOrder", next.actions.joinToString("\u001f"))
            .putString("characterOrder", next.characters.joinToString("\u001f"))
            .putBoolean("showActions", next.showActions).putBoolean("showCharacters", next.showCharacters)
            .putStringSet("hiddenActions", next.hiddenActions).putStringSet("hiddenCharacters", next.hiddenCharacters).apply()
    }
    companion object {
        @Volatile private var instance: EditorPreferencesStore? = null
        fun get(context: Context): EditorPreferencesStore = instance ?: synchronized(this) {
            instance ?: EditorPreferencesStore(context.applicationContext).also { instance = it }
        }
    }
}
