package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.preference.ArrowPreference

@Composable internal fun ApplicationServiceFields(provider: String, values: Map<String, JsonElement>,
    change: (Map<String, JsonElement>) -> Unit) {
    val definition = requireNotNull(SystemControls.definition(provider))
    val editKey = LocalNodeEditKey.current
    val picker = LocalOpenApplicationPicker.current
    if(provider != ApplicationServices.MEMORY && provider != ApplicationServices.SIM && provider != ApplicationServices.FOCUS) {
        FormPreferences { PreferenceSurface { ArrowPreference(title = when(provider) {
            ApplicationServices.KILL -> "选择应用 / 进程"
            ApplicationServices.START_SERVICE, ApplicationServices.STOP_SERVICE, ApplicationServices.SERVICE_RUNNING -> "选择应用 / 服务"
            ApplicationServices.START_ACTIVITY, ApplicationServices.ACTIVITY_VISIBLE -> "选择应用 / Activity"
            else -> "选择应用"
        }, summary = ApplicationPackageTargets.packageKey(provider)?.let { applicationTargetSummary(values, it) },
            onClick = { picker(editKey) }) } }
    }
    ParameterInputs(definition.parameters.filter { it.key != "spec" && it.key != ApplicationPackageTargets.SET_IDS }, values, choiceLabel = ApplicationServices::label, change = change)
    HintText(definition.description)
}

@Composable internal fun ApplicationIntentFields(vm: HukoriViewModel, node: ScriptNode, change: (ScriptNode) -> Unit) {
    val effective = collectionBody(node, vm)
    val provider = ApplicationServices.provider(effective)
    ApplicationServiceFields(provider, ApplicationServices.values(effective)) { values ->
        change(node.component?.let { node.copy(component = it.copy(arguments = values)) }
            ?: node.copy(configuration = values, boundParameters = emptyMap()))
    }
    NodeCollectionLink(vm, node.id, "extras", "Extras", ApplicationServices.extras(effective).extras.size)
}
