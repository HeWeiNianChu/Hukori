package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.runtime.*
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import top.yukonga.miuix.kmp.preference.*

@Composable internal fun DeviceCapabilityFields(vm: HukoriViewModel, provider: String, fields: List<ParameterField>,
    values: Map<String,JsonElement>, change: (Map<String,JsonElement>) -> Unit) {
    if(provider in LegacyScreenCapabilities.providers) { HintText(LegacyScreenCapabilities.MESSAGE,true); return }
    var state by remember { mutableStateOf<DeviceCapabilityState?>(null) }
    var error by remember { mutableStateOf("") }
    val backend by vm.repo.runtime.collectAsState()
    LaunchedEffect(backend) { try { state = withContext(Dispatchers.IO) { vm.repo.deviceCapabilityState() }; error = "" } catch(e: Exception) { error = e.message.orEmpty() } }
    val effective = fields.associate { it.key to it.defaultValue } + values
    val selectedScope = (effective["scope"] as? JsonPrimitive)?.contentOrNull
    val visible = fields.filter { it.key != "displayIds" && !(it.key == "matchMode" && selectedScope == DisplayScope.MAIN.name) }
    com.hewei.hukori.ui.design.HukoriFormSwap(visible,contentKey={list->list.map{it.key}}) { shown ->
        ParameterInputs(shown,values,choiceLabel = { key,value -> runCatching { DeviceCapabilities.label(key,value) }.getOrDefault(value) },change = change)
    }
    HukoriReveal(selectedScope == DisplayScope.SELECTED.name, scene = HukoriDisclosureScene.FormSection) {
        FormBlocks {
        val selected = (effective["displayIds"] as? JsonPrimitive)?.contentOrNull.orEmpty().split(',').map(String::trim).filter(String::isNotBlank).toSet()
        val connected = state?.displays.orEmpty().associateBy { it.id }
        val labels = (connected.keys + selected).associateWith { id -> (connected[id]?.name ?: "离线屏幕") + " / " + id }
        MultiChoice(labels, selected, "选择屏幕") { chosen -> change(values + ("displayIds" to JsonPrimitive(chosen.joinToString(",")))) }
        HukoriReveal(connected.isEmpty(), scene = HukoriDisclosureScene.DependentField) { EditorField("屏幕标识（多个用逗号分隔）",selected.joinToString(",")) { change(values + ("displayIds" to JsonPrimitive(it))) } }
    }
    }
    if(provider == DeviceCapabilities.TOUCH_READ || provider == DeviceCapabilities.TOUCH_MATCH) {
        val raw=(effective["source"] as? JsonPrimitive)?.contentOrNull == TouchSource.RAW_DEVICE.name
        HintText("按最近触摸事件计时，不含深度休眠；按所选单位向下取整。没有记录时报告不可用。",
            continuation=if(raw)"此来源按需读取原生状态，耗时高于系统分发来源；没有后台触摸监听。" else null)
        HukoriReveal(raw, scene = HukoriDisclosureScene.ValidationMessage) { state?.errors?.get(TouchSource.RAW_DEVICE.name)?.let { HintText(it,true) } }
    } else if(provider == DeviceCapabilities.SCREEN_CONTROL) HintText("关闭后交还系统控制；系统休眠或屏幕断开时自动结束，不改变系统休眠设置。")
    else if(provider == DeviceCapabilities.SCREEN_MATCH) HintText("判断应弦已应用的控制状态。没有可用屏幕或控制异常时报告不可用。")
    val validation = runCatching { DeviceCapabilities.parse(ScriptNode(provider=provider,configuration=effective)) }.exceptionOrNull()?.message
    HukoriReveal(validation != null, scene = HukoriDisclosureScene.ValidationMessage) { HintText(validation.orEmpty(),true) }
    val providerError=state?.errors?.get(provider)
    HukoriReveal(providerError != null, scene = HukoriDisclosureScene.ValidationMessage) { HintText(providerError.orEmpty(),true) }
    com.hewei.hukori.ui.design.HukoriReveal(error.isNotBlank(), scene = HukoriDisclosureScene.ValidationMessage){HintText(error,true)}
}
