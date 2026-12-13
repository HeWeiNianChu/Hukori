package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun SensorCapabilityFields(provider: String, values: Map<String, JsonElement>, change: (Map<String, JsonElement>) -> Unit) {
    val definition = requireNotNull(SensorCapabilities.definition(provider))
    val effective = definition.parameters.associate { it.key to it.defaultValue } + values
    val editKey = LocalNodeEditKey.current
    val openPicker = LocalOpenApplicationPicker.current
    ParameterInputs(definition.parameters.filter { it.key != "userId" && it.key != "packageName" }, values,
        choiceLabel = { key, value -> SensorCapabilities.label(provider, key, value) }, change = change)
    HukoriReveal((effective["user"] as? JsonPrimitive)?.content == "SPECIFIC", scene = HukoriDisclosureScene.DependentField) {
        ParameterInputs(definition.parameters.filter { it.key == "userId" }, values, change = change)
    }
    if (SensorCapabilities.sensor(provider) == SensorCapabilities.Sensor.APP) {
        FormPreferences {
            PreferenceSurface { ArrowPreference(title = "选择应用", summary = (effective["packageName"] as? JsonPrimitive)?.content?.ifBlank { "选择一个应用" },
                onClick = { openPicker(editKey) }) }
        }
        ParameterInputs(definition.parameters.filter { it.key == "packageName" }, values, change = change)
    }
    HintText(SensorCapabilities.explanation(provider), continuation = if (SensorCapabilities.isControl(provider))
        "确认控制状态后继续执行，不等待硬件切换完成。取消或指令结束不会自动恢复；应用覆盖不在重启后重放。" else null)
    val failure = runCatching { SensorCapabilities.parse(ScriptNode(provider = provider, configuration = effective), deferred = true) }.exceptionOrNull()
    HukoriReveal(failure != null, scene = HukoriDisclosureScene.ValidationMessage) { HintText(failure?.message.orEmpty(), true) }
}
