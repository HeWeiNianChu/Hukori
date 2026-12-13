package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun ApplicationActionFields(provider: String, values: Map<String, JsonElement>, showPicker: Boolean = true, change: (Map<String, JsonElement>) -> Unit) {
    val definition = requireNotNull(SystemControls.definition(provider))
    val effective = definition.parameters.associate { it.key to it.defaultValue } + values
    fun text(key: String) = (effective[key] as? JsonPrimitive)?.content.orEmpty()
    val editKey = LocalNodeEditKey.current
    val openPicker = LocalOpenApplicationPicker.current
    val packageKey = when(provider) {
        in ApplicationActions.targeted -> "packages"
        ApplicationActions.CLEAR_BACKGROUND -> "excludedPackages"
        ApplicationActions.FINISH_ACTIVITY -> "packageName"
        else -> null
    }
    if(packageKey != null && showPicker) {
        FormPreferences { PreferenceSurface { ArrowPreference(
            title = when(provider) { ApplicationActions.FINISH_ACTIVITY -> "选择应用 / Activity"; ApplicationActions.CLEAR_BACKGROUND -> "选择排除应用"; else -> "选择应用" },
            summary = if(provider == ApplicationActions.FINISH_ACTIVITY) text(packageKey).ifBlank { "选择应用及其 Activity" }
                else applicationTargetSummary(values, packageKey,
                    if(provider == ApplicationActions.CLEAR_BACKGROUND) "excludedApplicationSetIds" else "applicationSetIds"),
            onClick = { openPicker(editKey) }) } }
    }
    if(provider == ApplicationActions.CLEAR_BACKGROUND) {
        ParameterInputs(definition.parameters.filter { it.key == packageKey || it.key == "excludedApplicationSetIds" }, values, change = change)
        FormPreferences {
            definition.parameters.filter { it.key.startsWith("keep") }.forEach { field ->
                FormSwitchPreference(title = field.label, checked = text(field.key) == "YES",
                    onCheckedChange = { change(values + (field.key to JsonPrimitive(if(it) "YES" else "NO"))) })
            }
        }
    } else ParameterInputs(definition.parameters, values, choiceLabel = ApplicationActions::label, change = change)
    // Destructive semantics are visible before the node is confirmed, including component instances.
    HintText(definition.description)
}

/** Counts references, never expands a dynamic set merely to render a form. */
internal fun applicationTargetSummary(values: Map<String, JsonElement>, packageKey: String,
    setKey: String = ApplicationPackageTargets.SET_IDS): String {
    fun count(key: String) = (values[key] as? JsonPrimitive)?.content.orEmpty().lineSequence()
        .map(String::trim).filter(String::isNotEmpty).distinct().count()
    val packages = count(packageKey)
    val sets = count(setKey)
    return listOfNotNull(if(packages > 0) "$packages 个应用" else null,
        if(sets > 0) "$sets 个应用集" else null).joinToString(" / ").ifEmpty { "未选择" }
}
