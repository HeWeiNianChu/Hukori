package com.hewei.hukori.ui

import androidx.compose.runtime.*
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.LocalHukoriContentActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

@Composable internal fun SystemBarFields(vm: HukoriViewModel, provider: String,
    values: Map<String, JsonElement>, change: (Map<String, JsonElement>) -> Unit) {
    val definition = requireNotNull(SystemControls.definition(provider))
    val display = (values["displayId"] as? JsonPrimitive)?.content ?: "0"
    var displays by remember { mutableStateOf<List<DeviceDisplay>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var alive by remember { mutableStateOf(true) }
    val active by rememberUpdatedState(LocalHukoriContentActive.current)
    val current by rememberUpdatedState(values)
    val apply by rememberUpdatedState(change)
    DisposableEffect(Unit) { onDispose { alive = false } }
    fun update(next: Map<String, JsonElement>) { if (alive && active) apply(next) }
    val runtime by vm.repo.runtime.collectAsState()
    LaunchedEffect(runtime) {
        try {
            displays = withContext(Dispatchers.IO) { vm.repo.deviceCapabilityState().displays }
            error = null
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message ?: "显示屏列表暂不可用，可填写显示屏 ID" }
    }
    val labels = linkedMapOf("0" to "手机主屏 / 0").apply {
        displays.forEach { item -> item.logicalId?.let { put(it.toString(), "${item.name} / $it") } }
        if (display !in this) put(display, "当前选择 / $display")
    }
    FormBlocks {
        FormFields {
            CapabilityChoice("显示屏", display, labels.keys.toList(), { labels.getValue(it) }) {
                update(current + ("displayId" to JsonPrimitive(it)))
            }
            EditorField("显示屏 ID", display, reference = true, referenceKey = "displayId") {
                update(current + ("displayId" to JsonPrimitive(it)))
            }
        }
        if (provider in SystemBars.hideActions) {
            ParameterInputs(definition.parameters.filter { it.key != "displayId" }, values,
                choiceLabel = { key, value -> if (key == "cutout")
                    if (value == SystemBarCutout.EXTEND.name) "延伸到摄像头区域" else "保留摄像头安全区"
                    else value }, change = ::update)
        }
        HintText(definition.description, continuation = when {
            provider in SystemBars.hideActions -> "未勾选的特殊场景出现时暂交还系统，离开后恢复隐藏。同时出现多个场景时，须全部勾选才继续隐藏。" +
                if (provider == SystemBars.STATUS_HIDE) "默认延伸到摄像头区域；如需避让，可选择保留摄像头安全区。" else ""
            provider in SystemBars.conditions -> "明确选择保留的摄像头安全区不算系统栏占位；布局尚未确认、显示屏断开或状态未知时报告不可用。"
            else -> "控制保留在内存中；重启、用户切换、显示屏移除或模块退出后交还系统。"
        })
        HukoriReveal(error != null, scene = HukoriDisclosureScene.ValidationMessage) { HintText(error.orEmpty(), true) }
    }
}
