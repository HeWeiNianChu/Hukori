package com.hewei.hukori.ui

import androidx.compose.runtime.*
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.*
import kotlinx.serialization.json.JsonPrimitive
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.basic.TextButton

@Composable internal fun DeviceTriggerFields(spec: TriggerSpec, change: (TriggerSpec) -> Unit) {
    fun set(key: String, value: String) = change(spec.copy(configuration = spec.configuration + (key to JsonPrimitive(value))))
    val descriptions = mutableListOf<String>()
    fun hint(value: String) { descriptions += value }
    @Composable fun choice(key: String, title: String, default: String, labels: Map<String, String>) {
        val selected = DeviceTriggers.text(spec, key, default)
        CapabilityChoice(title, selected, labels.keys.toList(), valueLabel = { labels[it].orEmpty() }) { set(key, it) }
    }
    when (spec.provider) {
        in DeviceTriggers.measurements -> {
            FormPreferences { choice("change", "变化方式", "ANY", DeviceTriggers.changes) }
            HukoriReveal(DeviceTriggers.text(spec, "change", "ANY") != "ANY", scene = HukoriDisclosureScene.DependentField, modifier = Modifier.testTag("trigger_threshold_reveal")) {
                EditorField(if (spec.provider == DeviceTriggers.BATTERY_LEVEL) "电量阈值（%）" else "温度阈值（°C）", DeviceTriggers.text(spec, "threshold")) { set("threshold", it) }
            }
            hint(if (spec.provider == DeviceTriggers.BATTERY_LEVEL) "使用剩余电量百分比，范围为 0 至 100。" else "使用摄氏温度，支持负数和一位小数，例如 -5.5°C。")
            hint("跨过阈值时触发一次，继续处于该范围不会重复；离开范围后再次跨过才会触发。")
        }
        DeviceTriggers.USB -> {
            FormPreferences {
                choice("kind", "连接类型", "ANY", DeviceTriggers.usbKinds)
                choice("state", "触发状态", "ANY", DeviceTriggers.states(spec.provider))
            }
            hint("手机连接电脑等主机与 OTG 外设分别监听；切换 USB 功能不重复触发。仅供电的连接请使用充电连接变化。")
        }
        DeviceTriggers.CLIPBOARD -> {
            FormPreferences { choice("mode", "触发方式", "CHANGED", DeviceTriggers.clipboardModes) }
            hint("包含文本、HTML、图片及文件引用和清空。内容改变时会忽略重复复制；每次成功写入允许相同内容再次触发。图片及文件按引用判断变化。")
        }
        DeviceTriggers.BOOT -> hint("系统完成启动、已有规则加载后触发。同一次开机至多一次；模块重载、切换用户或随后新增规则不补发。")
        else -> {
            FormPreferences { choice("state", "触发状态", "ANY", DeviceTriggers.states(spec.provider)) }
            hint(if (spec.provider == DeviceTriggers.POWER) "监听外部电源接通与断开，包含有线及无线供电；满电或暂停充电仍属于已接通。" else "以系统确认的输入法可见状态为准，各用户及显示屏分别处理。")
        }
    }
    if (spec.provider != DeviceTriggers.BOOT) hint("首次启用只建立当前状态；重复通知不触发。")
    if (descriptions.isNotEmpty()) HintText(descriptions.joinToString("\n\n"))
}
