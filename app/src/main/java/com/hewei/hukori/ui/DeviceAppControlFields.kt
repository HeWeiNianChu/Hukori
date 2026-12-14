package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import com.hewei.hukori.model.DeviceAppControls
import com.hewei.hukori.model.SystemControls
import com.hewei.hukori.ui.design.HukoriFormSwap
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun DeviceAppControlFields(provider: String, values: Map<String, JsonElement>, change: (Map<String, JsonElement>) -> Unit) {
    val definition = requireNotNull(SystemControls.definition(provider))
    val effective = definition.parameters.associate { it.key to it.defaultValue } + values
    val editKey = LocalNodeEditKey.current
    val open = LocalOpenApplicationPicker.current
    fun text(key: String) = (effective[key] as? JsonPrimitive)?.content.orEmpty()
    @Composable fun inputs(vararg keys: String) {
        ParameterInputs(definition.parameters.filter { it.key in keys }, values, DeviceAppControls::label, change)
    }
    @Composable fun packages(key: String) {
        val excluding = key == "excludedPackages"
        val setKey = if (excluding) "excludedApplicationSetIds" else com.hewei.hukori.model.ApplicationPackageTargets.SET_IDS
        val summary = if (provider in DeviceAppControls.batchActions) {
            applicationTargetSummary(effective, key, setKey)
        } else {
            val names = text(key).lines().filter(String::isNotBlank)
            when (names.size) { 0 -> if (provider == DeviceAppControls.VPN) "任意应用" else "从已安装应用中选择"; 1 -> names.first(); else -> "已选择 ${names.size} 个应用" }
        }
        FormPreferences { PreferenceSurface {
            ArrowPreference(title = if (excluding) "选择排除应用" else "选择应用",
                summary = summary,
                modifier = androidx.compose.ui.Modifier.formPreferenceInteraction(), onClick = { open(editKey) })
        } }
        inputs(key)
    }
    when (provider) {
        DeviceAppControls.WIFI -> {
            inputs("unit", "compare")
            HukoriFormSwap(text("unit")) { unit -> inputs(if (unit == "DBM") "dbm" else "level") }
        }
        DeviceAppControls.REMOVE_TASKS -> {
            inputs("scope")
            HukoriFormSwap(text("scope")) { scope ->
                FormBlocks {
                    if (scope == "ALL") { packages("excludedPackages"); inputs("keepVisible") }
                    else packages("packages")
                }
            }
        }
        in DeviceAppControls.packageChanges -> packages("packages")
        DeviceAppControls.VPN -> { packages("packageName"); inputs("state") }
        in DeviceAppControls.packageConditions -> { packages("packageName"); inputs("state") }
        else -> ParameterInputs(definition.parameters, values, DeviceAppControls::label, change)
    }
    HintText(definition.description)
}
