package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.SourceDiagnostic
import com.hewei.hukori.ui.design.HukoriLabelledInputLayout
import com.hewei.hukori.ui.design.HukoriTextField
import com.hewei.hukori.ui.design.rememberPopupAction
import com.hewei.hukori.ui.design.rememberPopupSnapshot
import com.hewei.hukori.ui.editor.navigate
import io.github.rosemoe.sora.widget.CodeEditor
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal fun parseEditorLocation(text: String, lineCount: Int): Pair<Int, Int>? {
    val parts = text.trim().split(':')
    if (parts.size !in 1..2) return null
    val line = parts[0].toIntOrNull()?.takeIf { it in 1..lineCount } ?: return null
    val column = if (parts.size == 1) 1 else parts[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
    return line to column
}

@Composable internal fun EditorGoToDialog(show: Boolean, editor: CodeEditor?, dismiss: () -> Unit) {
    var location by rememberSaveable { mutableStateOf(((editor?.cursor?.leftLine ?: 0) + 1).toString()) }
    LaunchedEffect(show) { if (show) location = ((editor?.cursor?.leftLine ?: 0) + 1).toString() }
    val lineCount = rememberPopupSnapshot(show, (editor?.lineCount ?: 1).coerceAtLeast(1))
    val action = rememberPopupAction(show)
    fun cancel() { action.execute(dismiss) }
    val parsed = parseEditorLocation(location, lineCount)
    fun jump() {
        parsed?.let { (line, column) ->
            if (action.execute { editor?.takeUnless { it.isReleased }?.navigate(SourceDiagnostic(line, column, "")) }) dismiss()
        }
    }
    FormOverlayDialog(scrollHeader=true, show = show, title = "跳转到行列", summary = "共 $lineCount 行 / 支持 行号 或 行:列", onDismissRequest = ::cancel, onDismissFinished = action::finish) {
        FormDialogBody(actions = {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = ::cancel, modifier = Modifier.weight(1f)) { Text("取消") }
                Button(onClick = ::jump, enabled = parsed != null && editor != null,
                    modifier = Modifier.weight(1f).testTag("editor_goto_confirm"), colors = ButtonDefaults.buttonColorsPrimary()) { Text("跳转") }
            }
        }) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HukoriLabelledInputLayout(label = "行号或 行:列", modifier = Modifier.weight(1f)) { geometry ->
                    HukoriTextField(location, { location = it }, modifier = Modifier.fillMaxWidth().testTag("editor_goto_input"),
                        label = "行号或 行:列", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Go),
                        onKeyboardAction = { jump() }, geometry = geometry)
                }
                LineWheel(parsed?.first ?: 1, lineCount) { line ->
                    location = if (location.contains(':') && parsed != null) "$line:${parsed.second}" else line.toString()
                }
            }
            com.hewei.hukori.ui.design.HukoriReveal(location.isNotEmpty() && parsed == null, scene = HukoriDisclosureScene.ValidationMessage) { Text("请输入 1–$lineCount 范围内的行号", color = MiuixTheme.colorScheme.error) }
        }
    }
}

/** Official wheel with the existing line/column draft and explicit jump boundary. */
@Composable private fun LineWheel(value: Int, count: Int, select: (Int) -> Unit) {
    val active by rememberUpdatedState(com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
    var alive by remember { mutableStateOf(true) }
    DisposableEffect(Unit) { onDispose { alive = false } }
    val currentSelect by rememberUpdatedState(select)
    NumberPicker(value = value, onValueChange = { if (active && alive) currentSelect(it) },
        range = 1..count, visibleItemCount = 3, itemHeight = 40.dp,
        modifier = Modifier.width(80.dp).testTag("editor_goto_wheel").semantics {
            contentDescription = "行号滚轮"
            stateDescription = "第 $value 行"
            customActions = listOf(
                CustomAccessibilityAction("上一行") { if (active && alive) currentSelect((value - 1).coerceAtLeast(1)); active && alive },
                CustomAccessibilityAction("下一行") { if (active && alive) currentSelect((value + 1).coerceAtMost(count)); active && alive })
        })
}
