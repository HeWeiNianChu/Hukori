package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriFormSwap
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.preference.ArrowPreference

/** Match the inline form's validation, including built-in component arguments. */
internal fun stateConditionValidationMessage(fragment: NodeFragment, definition: CapabilityDefinition?): String? {
    val provider = if (fragment.component != null) definition?.script?.provider else fragment.node?.provider
    if (provider !in StateConditions.providers) return null
    val values = fragment.component?.arguments ?: fragment.node?.let { it.configuration + it.boundParameters }.orEmpty()
    return stateConditionValidationMessage(requireNotNull(provider), values)
}

internal fun stateConditionValidationMessage(provider: String, values: Map<String, JsonElement>): String? =
    runCatching { StateConditions.parse(ScriptNode(provider = provider, configuration = values), deferred = true) }.exceptionOrNull()?.message

@Composable internal fun StateConditionFields(provider: String, values: Map<String, JsonElement>, change: (Map<String, JsonElement>) -> Unit) {
    val definition = requireNotNull(StateConditions.definition(provider))
    val effective = definition.parameters.associate { it.key to it.defaultValue } + values
    fun text(key: String) = (effective[key] as? JsonPrimitive)?.content.orEmpty()
    fun set(key: String, value: String) = change(values + (key to JsonPrimitive(value)))
    when (provider) {
        StateConditions.TIME_RANGE -> FormPreferences {
            TimeMinuteField("起始时间", text("start"), "start") { set("start", it) }
            TimeMinuteField("结束时间", text("end"), "end") { set("end", it) }
        }
        StateConditions.CALENDAR -> {
            FormPreferences { CapabilityChoice("判断方式", text("mode"), StateConditions.calendarModes.keys.toList(), StateConditions.calendarModes::getValue) { set("mode", it) } }
            HukoriFormSwap(text("mode")) { mode ->
                when (mode) {
                    "WEEKDAYS" -> FormPreferences {
                        MultiChoice(TimeTriggers.weekdays, text("weekdays").split(',').filter(String::isNotBlank).toSet(), "星期") {
                            set("weekdays", it.sorted().joinToString(","))
                        }
                    }
                    "DATE" -> EditorField("日期（YYYY-MM-DD）", text("date"), reference = true) { set("date", it) }
                    else -> FormFields {
                        EditorField("起始日期（YYYY-MM-DD）", text("startDate"), reference = true) { set("startDate", it) }
                        EditorField("结束日期（YYYY-MM-DD）", text("endDate"), reference = true) { set("endDate", it) }
                    }
                }
            }
        }
        StateConditions.APP -> {
            val editKey = LocalNodeEditKey.current
            val openPicker = LocalOpenApplicationPicker.current
            FormPreferences { PreferenceSurface { ArrowPreference(title = "选择应用", summary = text("packageName").ifBlank { "选择一个应用" }, onClick = { openPicker(editKey) }) } }
            EditorField("应用包名", text("packageName"), reference = true) { set("packageName", it) }
        }
        else -> ParameterInputs(definition.parameters, values, choiceLabel = SystemControls::label, change = change)
    }
    HintText(definition.description)
    val failure = stateConditionValidationMessage(provider, effective)
    HukoriReveal(failure != null, scene = HukoriDisclosureScene.ValidationMessage) { HintText(failure.orEmpty(), true) }
}
