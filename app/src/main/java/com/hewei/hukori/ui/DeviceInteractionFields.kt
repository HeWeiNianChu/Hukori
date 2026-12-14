package com.hewei.hukori.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.hewei.hukori.data.ClipboardImageImport
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicBoolean
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun DeviceInteractionFields(provider: String, values: Map<String, JsonElement>, change: (Map<String, JsonElement>) -> Unit) {
    val editKey = LocalNodeEditKey.current
    val openPicker = LocalOpenApplicationPicker.current
    val definition = requireNotNull(SystemControls.definition(provider))
    val effective = definition.parameters.associate { it.key to it.defaultValue } + values
    fun text(key: String) = (effective[key] as? JsonPrimitive)?.content.orEmpty()
    fun update(key: String, value: String) = change(values + (key to JsonPrimitive(value)))
    fun shown(key: String) = when(key) {
        "text" -> provider != DeviceInteractions.WRITE || text("type") == "TEXT"
        "image" -> text("type") == "IMAGE"
        "keyCode" -> text("key") == "CUSTOM"
        "holdMs" -> text("press") == "LONG"
        "gapMs" -> text("press") == "DOUBLE"
        "durationMs" -> text("mode") == "ONCE"
        "pattern" -> text("mode") == "WAVEFORM"
        "packageName" -> text("target") == "APP"
        "textCombination" -> text("text").lines().count(String::isNotBlank) > 1
        else -> true
    }
    val dynamic = setOf("image", "keyCode", "holdMs", "gapMs", "durationMs", "pattern", "packageName", "textCombination") + if(provider == DeviceInteractions.WRITE) setOf("text") else emptySet()
    // ParameterInputs owns adjacent preference boundaries; FormFlow propagates through reveals.
    definition.parameters.forEach { field -> key(provider, field.key) {
        @Composable fun renderField() {
            if(field.key == "image") ClipboardImageField(text("image")) { update("image", it) }
            else if(field.key == "packageName") FormBlocks {
                FormPreferences { PreferenceSurface { ArrowPreference(title="选择应用", summary=text("packageName").ifBlank { "选择一个播放器" }, onClick={ openPicker(editKey) }) } }
                ParameterInputs(listOf(field), values, choiceLabel=DeviceInteractions::label, change=change)
            }
            else ParameterInputs(listOf(field), values, choiceLabel = DeviceInteractions::label, change = change)
        }
        if(field.key in dynamic) HukoriReveal(shown(field.key), scene = HukoriDisclosureScene.DependentField) { renderField() } else renderField()
    } }
    HintText(definition.description, continuation = when(provider) {
        DeviceInteractions.WRITE -> "选择的大图会按比例压缩后保存到本节点；需要保留原文件时可填写路径或 URI。取消节点不会保留图片文件或长期读取授权。"
        DeviceInteractions.READ, DeviceInteractions.CLIP_STATE, DeviceInteractions.CLIP_TYPE, DeviceInteractions.CLIP_TEXT -> "锁定或未授权时报告无法读取。图片 URI 在剪贴板被替换后可能失效；需要长期使用时应及时保存图片。"
        DeviceInteractions.SPEAK -> "语言标签例如 zh-CN、en-US；留空使用引擎默认语言。没有语音引擎或所选语言数据时报告原因。"
        else -> null
    })
}

@Composable internal fun ClipboardImageField(value: String, change: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latest by rememberUpdatedState(change)
    val active by rememberUpdatedState(LocalHukoriContentActive.current && LocalEntryActive.current)
    val alive = remember { AtomicBoolean(true) }
    DisposableEffect(Unit) { onDispose { alive.set(false) } }
    var loading by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri != null && alive.get() && active) scope.launch {
            loading = true
            try {
                val imported = withContext(Dispatchers.IO) { ClipboardImageImport.read(context, uri) }
                if(alive.get() && active) { failure = ""; latest(imported) }
            } catch(t: Exception) { if(alive.get() && active && t !is kotlinx.coroutines.CancellationException) failure = t.message ?: "无法读取图片" }
            finally { if(alive.get()) loading = false }
        }
    }
    FormBlocks {
        HukoriReveal(!value.startsWith("data:image/"), scene = HukoriDisclosureScene.DependentField) {
            EditorField("图片路径 / URI / 引用", value, reference = true, referenceKey = "clipboardImage", change = change)
        }
        TextButton(if(value.startsWith("data:image/")) "更换所选图片" else "选择本地图片", { picker.launch(arrayOf("image/*")) }, enabled = !loading)
        HukoriReveal(value.startsWith("data:image/"), scene = HukoriDisclosureScene.DependentField) {
            TextButton("改为填写路径或引用", { change("") }, enabled = !loading)
        }
        HukoriReveal(failure.isNotEmpty(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(failure, true) }
    }
}
