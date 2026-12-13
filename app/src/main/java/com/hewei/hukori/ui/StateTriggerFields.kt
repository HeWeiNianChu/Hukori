package com.hewei.hukori.ui

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.serialization.json.JsonPrimitive
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.basic.TextButton

@Composable internal fun StateTriggerFields(spec: TriggerSpec, change: (TriggerSpec) -> Unit) {
    fun set(key: String, value: String) = change(spec.copy(configuration = spec.configuration + (key to JsonPrimitive(value))))
    val descriptions = mutableListOf<String>()
    fun hint(text: String) { descriptions += text }
    @Composable fun field(label: String, value: String, onChange: (String) -> Unit) {
        Column { EditorField(label, value, change = onChange) }
    }
    @Composable fun choice(key: String, title: String, default: String, labels: Map<String, String>) {
        val selected = StateTriggers.text(spec, key, default)
        CapabilityChoice(title, selected, labels.keys.toList(), valueLabel = { labels[it].orEmpty() }) { set(key, it) }
    }
    FormPreferences {
        if (spec.provider != StateTriggers.WIFI_SIGNAL) choice("state", "触发状态", "ANY", StateTriggers.targetLabels(spec.provider))
        if (spec.provider == StateTriggers.VPN) {
            val editKey = LocalNodeEditKey.current
            val open = LocalOpenApplicationPicker.current
            PreferenceSurface { ArrowPreference(title = "指定应用（可选）",
                summary = StateTriggers.text(spec, "packageName").ifEmpty { "任意应用" },
                modifier = Modifier.formPreferenceInteraction(), onClick = { open(editKey) }) }
        }
        if(spec.provider==StateTriggers.MOBILE_DATA) {
            choice("sim", "监听 SIM 卡", "DEFAULT", linkedMapOf("DEFAULT" to "默认上网卡", "SLOT" to "指定卡槽"))
            HukoriReveal(StateTriggers.text(spec,"sim","DEFAULT")=="SLOT", scene = HukoriDisclosureScene.DependentField) { choice("slot","SIM 卡槽","0",(0..7).associate{it.toString() to "SIM ${it+1}"}) }
        }
    }
    if (spec.provider == StateTriggers.VPN) {
        val current by rememberUpdatedState(spec)
        EditorField("应用包名（留空为任意应用）", StateTriggers.text(spec, "packageName")) {
            change(current.copy(configuration = current.configuration + ("packageName" to JsonPrimitive(it))))
        }
    }
    when (spec.provider) {
        StateTriggers.VPN -> hint("只匹配当前用户。断开时使用此前的连接应用；留空包含系统 VPN。")
        StateTriggers.WIFI_CONNECTION -> {
            hint("留空匹配任意网络；同时填写时须同时匹配。断开时使用此前的连接信息；无缝漫游不单独触发。")
        }
        StateTriggers.BLUETOOTH_CONNECTION -> {
            hint("留空匹配任意设备；同时填写时须同时匹配。配对及音频配置切换不会作为连接事件。")
        }
        StateTriggers.MOBILE_DATA -> {
            hint("监听移动流量开关的开启与关闭，默认跟随上网卡；更换默认上网卡只更新监听基线。")
        }
        StateTriggers.WIFI_SIGNAL -> hint("只在已连接 Wi-Fi 的信号格数变化时触发。同一格数内的 dBm 波动不触发，事件同时提供格数与 dBm。")
        StateTriggers.DARK -> hint("系统实际切换为深色或浅色外观时触发，支持自动切换。")
        StateTriggers.DND -> hint("仅开启与关闭之间的变化触发，事件附带具体勿扰模式。")
    }
    hint("首次启用只建立当前状态；重复通知及开启中、关闭中等过渡状态不触发。")
    if (descriptions.isNotEmpty()) HintText(descriptions.joinToString("\n\n"))
}
