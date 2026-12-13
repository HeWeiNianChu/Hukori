package com.hewei.hukori.ui

import androidx.compose.runtime.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive

@Composable internal fun TouchIdleTriggerFields(vm: HukoriViewModel, spec: TriggerSpec, change: (TriggerSpec) -> Unit) {
    fun set(key: String, value: String) = change(spec.copy(configuration = spec.configuration + (key to JsonPrimitive(value))))
    val scope = TouchIdleTriggers.text(spec, "scope", "ALL")
    var displays by remember { mutableStateOf(emptyList<DeviceDisplay>()) }
    var error by remember { mutableStateOf("") }
    val backend by vm.repo.runtime.collectAsState()
    LaunchedEffect(backend) {
        try { displays = withContext(Dispatchers.IO) { vm.repo.deviceCapabilityState().displays }; error = "" }
        catch(failure: Exception) { if(failure is CancellationException) throw failure; error = failure.message.orEmpty() }
    }
    EditorField("无操作时长", TouchIdleTriggers.text(spec,"duration","10")) { set("duration", it) }
    FormPreferences {
        CapabilityChoice("时间单位", TouchIdleTriggers.text(spec,"unit","MINUTES"), TouchIdleTriggers.units.keys.toList(),
            valueLabel = { TouchIdleTriggers.units[it].orEmpty() }) { set("unit", it) }
        CapabilityChoice("屏幕范围", scope, DisplayScope.entries.map { it.name },
            valueLabel = { runCatching { DisplayScope.valueOf(it).label }.getOrDefault(it) }) { set("scope", it) }
    }
    HukoriReveal(scope == "SELECTED", scene = HukoriDisclosureScene.DependentField) {
        FormBlocks {
            val selected = TouchIdleTriggers.text(spec,"displayIds").split(',').map(String::trim).filter(String::isNotBlank).toSet()
            val connected = displays.associateBy { it.id }
            val labels = (connected.keys + selected).associateWith { "${connected[it]?.name ?: "离线屏幕"} / $it" }
            MultiChoice(labels, selected, "选择屏幕") { set("displayIds", it.sorted().joinToString(",")) }
            HukoriReveal(connected.isEmpty(), scene = HukoriDisclosureScene.DependentField) {
                EditorField("屏幕标识（多个用逗号分隔）", TouchIdleTriggers.text(spec,"displayIds")) { set("displayIds", it) }
            }
        }
    }
    HintText("从启用就绪时开始计时，深度睡眠不计入。所选范围内任一屏幕的点击、移动、多指及注入触摸会重新计时；按键、悬停和滚轮不计入。",
        continuation = "每段无操作只触发一次，下次触摸后重新计时。手指按住不动且没有新事件时继续计时；亮屏和息屏本身不会重置。")
    HukoriReveal(error.isNotBlank(), scene = HukoriDisclosureScene.ValidationMessage) { HintText(error,true) }
}
