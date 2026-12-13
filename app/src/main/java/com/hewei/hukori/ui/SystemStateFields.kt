package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.preference.ArrowPreference

internal fun systemStateValidationMessage(fragment: NodeFragment, definition: CapabilityDefinition?): String? {
    val provider = if(fragment.component != null) definition?.script?.provider else fragment.node?.provider
    if(provider !in SystemStateCapabilities.providers) return null
    val values = fragment.component?.arguments ?: fragment.node?.let { it.configuration + it.boundParameters }.orEmpty()
    return runCatching { SystemStateCapabilities.parse(ScriptNode(provider = requireNotNull(provider), configuration = values), deferred = true) }.exceptionOrNull()?.message
}

@Composable internal fun SystemStateFields(provider: String, values: Map<String, JsonElement>, change: (Map<String, JsonElement>) -> Unit) {
    val definition = requireNotNull(SystemStateCapabilities.definition(provider))
    val effective = definition.parameters.associate { it.key to it.defaultValue } + values
    fun text(key: String) = (effective[key] as? JsonPrimitive)?.content.orEmpty()
    fun set(key: String, value: String) = change(values + (key to JsonPrimitive(value)))
    val key = LocalNodeEditKey.current
    val open = LocalOpenApplicationPicker.current
    when(provider) {
        in SystemStateCapabilities.applications -> {
            FormPreferences { PreferenceSurface { ArrowPreference(title = "选择应用", summary = text("packageName").ifBlank { "选择一个应用" }, onClick = { open(key) }) } }
            EditorField("应用包名", text("packageName"), reference = true) { set("packageName", it) }
            FormPreferences { CapabilityChoice("状态是否满足", text("state"), listOf("ON", "OFF"), { SystemStateCapabilities.label("state", it) }) { set("state", it) } }
        }
        SystemStateCapabilities.CONNECT -> {
            FormPreferences { PreferenceSurface { ArrowPreference(title = "已保存的 WiFi", summary = text("ssid").ifBlank { "选择网络" }, onClick = { open(key) }) } }
            FormFields {
                EditorField("已保存网络 ID", text("networkId"), reference = true) { set("networkId", it) }
                EditorField("WiFi 名称", text("ssid"), reference = true) { set("ssid", it) }
            }
        }
        SystemStateCapabilities.DATA_SIM -> {
            FormPreferences { CapabilityChoice("选择方式", text("selection"), SystemStateCapabilities.simModes.keys.toList(), SystemStateCapabilities.simModes::getValue) { set("selection", it) } }
            HukoriReveal(text("selection") == "SLOT", scene = HukoriDisclosureScene.DependentField) {
                EditorField("SIM 槽位（从 1 开始）", text("slot"), reference = true) { set("slot", it) }
            }
        }
        else -> ParameterInputs(definition.parameters, values, choiceLabel = SystemStateCapabilities::label, change = change)
    }
    HintText(definition.description)
    val failure = runCatching { SystemStateCapabilities.parse(ScriptNode(provider = provider, configuration = effective), deferred = true) }.exceptionOrNull()?.message
    HukoriReveal(failure != null, scene = HukoriDisclosureScene.ValidationMessage) { HintText(failure.orEmpty(), true) }
}
