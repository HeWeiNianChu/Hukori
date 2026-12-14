package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import kotlinx.coroutines.delay
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.input.KeyboardCapitalization
import com.hewei.hukori.ui.design.HukoriTextField
import com.hewei.hukori.ui.design.rememberPopupAction
import com.hewei.hukori.ui.design.rememberPopupSnapshot
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.IntegerSliderPreference
import com.hewei.hukori.ui.editor.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.preference.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable internal fun EditorSettingsPage(back: () -> Unit, openLayout: () -> Unit) {
    val store = rememberEditorPreferencesStore()
    val prefs by store.preferences.collectAsStateWithLifecycle()
    var reset by rememberSaveable { mutableStateOf("") }
    PageList("编辑器设置", back, overlay = {
        val target = reset
        ConfirmDialog(reset.isNotEmpty(), "恢复${reset}默认设置", "仅恢复此组设置。", { reset = "" }) {
            store.update(if (target == "文字与缩进") store.preferences.value.resetTypography() else store.preferences.value.resetDisplay()); reset = ""
        }
    }) {
        sectionTitle("文字与缩进")
        item { FormPreferences {
            IntegerSliderPreference("字号", prefs.textSize, 10..28, "sp", "editor_font_size",
                preview = { store.preview(store.preferences.value.copy(textSize = it)) }) { store.update(store.preferences.value.copy(textSize = it)) }
            IntegerSliderPreference("缩进宽度", prefs.tabWidth, 2..8, "", "editor_tab_width",
                preview = { store.preview(store.preferences.value.copy(tabWidth = it)) }) { store.update(store.preferences.value.copy(tabWidth = it)) }
            FormSwitchPreference(title = "使用制表符", summary = "关闭时使用空格缩进", checked = prefs.useTabs, onCheckedChange = { store.update(store.preferences.value.copy(useTabs = it)) })
            BasicComponent(title = "恢复文字与缩进默认设置", onClick = { reset = "文字与缩进" })
        } }
        sectionTitle("预览")
        item { Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(16.dp)) {
            val indent = if (prefs.whitespace) "·".repeat(prefs.tabWidth) else " ".repeat(prefs.tabWidth)
            Text((if (prefs.lineNumbers) "1  " else "") + "if (ready) {\n" + (if (prefs.lineNumbers) "2  " else "") + indent + "run();\n" + (if (prefs.lineNumbers) "3  " else "") + "}",
                fontFamily = FontFamily.Monospace, fontSize = prefs.textSize.sp, modifier = Modifier.testTag("editor_typography_preview"))
        } }
        sectionTitle("显示")
        item { FormPreferences {
            FormSwitchPreference(title = "行号", checked = prefs.lineNumbers, onCheckedChange = { store.update(store.preferences.value.copy(lineNumbers = it)) })
            FormSwitchPreference(title = "自动换行", checked = prefs.wordwrap, onCheckedChange = { store.update(store.preferences.value.copy(wordwrap = it)) })
            FormSwitchPreference(title = "显示空白字符", checked = prefs.whitespace, onCheckedChange = { store.update(store.preferences.value.copy(whitespace = it)) })
            FormSwitchPreference(title = "粘性滚动", summary = "滚动时保留当前代码块的起始行", checked = prefs.stickyScroll, onCheckedChange = { store.update(store.preferences.value.copy(stickyScroll = it)) })
            FormSwitchPreference(title = "代码缩略图", checked = prefs.minimap, onCheckedChange = { store.update(store.preferences.value.copy(minimap = it)) })
            BasicComponent(title = "恢复显示默认设置", onClick = { reset = "显示" })
        } }
        sectionTitle("快捷面板")
        item { FormPreferences { ArrowPreference(title = "布局与顺序", summary = "显示与隐藏、排数、排序和自定义字符", onClick = openLayout) } }
    }
}
@Composable private fun rememberEditorPreferencesStore(): EditorPreferencesStore {
    val context = LocalContext.current
    return remember(context.applicationContext) { EditorPreferencesStore.get(context) }
}
@Composable internal fun ShortcutSettingsPage(back: () -> Unit) {
    val store = rememberEditorPreferencesStore()
    val layout by store.layout.collectAsStateWithLifecycle()
    var resetting by rememberSaveable { mutableStateOf(false) }
    var characterDialog by rememberSaveable { mutableStateOf(false) }
    var original by rememberSaveable { mutableStateOf<String?>(null) }
    var character by rememberSaveable { mutableStateOf("") }
    var characterVisible by rememberSaveable { mutableStateOf(true) }
    var revealCharacter by remember { mutableStateOf<String?>(null) }
    val characterAction = rememberPopupAction(characterDialog)
    val characterPreview = remember { BringIntoViewRequester() }
    val undo = com.hewei.hukori.ui.design.LocalHukoriUndo.current
    LaunchedEffect(revealCharacter) {
        if (revealCharacter != null) { delay(300); characterPreview.bringIntoView() }
    }
    PageList("快捷面板", back, overlay = {
        ConfirmDialog(resetting, "恢复快捷面板", "恢复默认排数、顺序及显示状态，保留当前字符及自定义内容。", { resetting = false }) {
            store.updateLayout(store.layout.value.resetArrangement()); resetting = false
        }
        FormOverlayDialog(scrollHeader=true, show = characterDialog, title = if (original == null) "添加字符" else "编辑字符",
            summary = "支持 1–8 个字符，点击编辑，长按拖动排序", onDismissRequest = { characterAction.execute { characterDialog = false } }, onDismissFinished = characterAction::finish) {
            val error = rememberPopupSnapshot(characterDialog, shortcutCharacterError(character, layout.characters, original))
            FormDialogBody(actions = {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { characterAction.execute { characterDialog = false } }, modifier = Modifier.weight(1f)) { Text("取消") }
                    Button(onClick = {
                        val next = store.layout.value.replaceCharacter(original, character)
                        val saved = next.copy(hiddenCharacters = if (characterVisible) next.hiddenCharacters - character else next.hiddenCharacters + character)
                        val reveal = character
                        if (characterAction.execute { store.updateLayout(saved); revealCharacter = reveal }) characterDialog = false
                    }, enabled = error == null, modifier = Modifier.weight(1f).testTag("shortcut_character_save"),
                        colors = ButtonDefaults.buttonColorsPrimary()) { Text("保存") }
                }
            }) {
                HukoriTextField(character, { character = it }, modifier = Modifier.fillMaxWidth().formContent(FormContentKind.FIELD).testTag("shortcut_character_input"),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false))
                com.hewei.hukori.ui.design.HukoriReveal(error!=null && character.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage){Text(error.orEmpty(),color=MiuixTheme.colorScheme.error)}
                FormSwitchPreference(title = "在快捷栏显示", checked = characterVisible, onCheckedChange = { characterVisible = it },
                    modifier = Modifier.testTag("shortcut_character_visible"))
                if (original != null) EditorIcon("Delete","删除字符",tag="shortcut_character_delete",click={
                    val removed = original
                    val snapshot = store.layout.value
                    if (characterAction.execute {
                        store.updateLayout(snapshot.copy(characters = snapshot.characters.filterNot { it == removed }))
                        undo?.showUndo("已删除字符「$removed」", onUndo = { store.updateLayout(snapshot) })
                    }) characterDialog = false
                })
            }
        }
    }) {
        sectionTitle("布局与显示")
        item { FormPreferences {
            FormSwitchPreference(title = "显示快捷操作", checked = layout.showActions, modifier = Modifier.testTag("shortcut_show_actions"),
                onCheckedChange = { store.updateLayout(store.layout.value.copy(showActions = it)) })
            FormSwitchPreference(title = "显示快捷字符", checked = layout.showCharacters, modifier = Modifier.testTag("shortcut_show_characters"),
                onCheckedChange = { store.updateLayout(store.layout.value.copy(showCharacters = it)) })
            BasicComponent(title = "恢复默认布局", onClick = { resetting = true })
        } }
        item { HintText("点击操作可隐藏或恢复；点击字符可编辑、隐藏或删除。长按拖动排序，浅色项目表示已隐藏。") }
        sectionTitle("操作")
        item { FormPreferences {
            IntegerSliderPreference("显示排数", layout.actionRows, 1..3, "排", "editor_action_rows",
                preview = { store.previewLayout(store.layout.value.copy(actionRows = it)) }) { store.updateLayout(store.layout.value.copy(actionRows = it)) }
            ShortcutGrid(layout.actions, layout.actionRows, Modifier.testTag("shortcut_actions_preview"),
                onMove = { from, to -> store.updateLayout(store.layout.value.copy(actions = moveShortcut(store.layout.value.actions, from, to))) }) { id, modifier ->
                val action = EditorShortcut.valueOf(id)
                ShortcutCell(action.title, action.icon(), text = action.shortLabel(), tooltip = false, height = ShortcutRowHeight,
                    modifier = modifier.alpha(if (id in layout.hiddenActions) .4f else 1f).semantics {
                        stateDescription = if (id in layout.hiddenActions) "已隐藏" else "显示"
                    }) {
                    store.updateLayout(layout.copy(hiddenActions = if (id in layout.hiddenActions) layout.hiddenActions - id else layout.hiddenActions + id))
                }
            }
        } }
        item { Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            Box(Modifier.weight(1f)){SectionTitle("字符")}
            EditorIcon("Add","添加字符",tag="shortcut_character_add",click={original=null;character="";characterVisible=true;characterDialog=true})
        } }
        item { FormPreferences {
            IntegerSliderPreference("显示排数", layout.characterRows, 1..3, "排", "editor_character_rows",
                preview = { store.previewLayout(store.layout.value.copy(characterRows = it)) }) { store.updateLayout(store.layout.value.copy(characterRows = it)) }
            ShortcutGrid(layout.characters, layout.characterRows, Modifier.bringIntoViewRequester(characterPreview).testTag("shortcut_characters_preview"),
                onMove = { from, to -> store.updateLayout(store.layout.value.copy(characters = moveShortcut(store.layout.value.characters, from, to))) }, revealItem = revealCharacter) { symbol, modifier ->
                ShortcutCell("编辑字符 $symbol", text = symbol, character = true, tooltip = false, height = ShortcutRowHeight,
                    modifier = modifier.alpha(if (symbol in layout.hiddenCharacters) .4f else 1f).semantics {
                        stateDescription = if (symbol in layout.hiddenCharacters) "已隐藏" else "显示"
                    }) {
                    original = symbol; character = symbol; characterVisible = symbol !in layout.hiddenCharacters; characterDialog = true
                }
            }
        } }
    }
}
