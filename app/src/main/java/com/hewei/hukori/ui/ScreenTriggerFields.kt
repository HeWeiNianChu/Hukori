package com.hewei.hukori.ui

import androidx.compose.runtime.*
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.hewei.hukori.model.*
import com.hewei.hukori.model.ScreenTriggers as S
import com.hewei.hukori.ui.design.*
import kotlinx.serialization.json.JsonPrimitive
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.basic.TextButton

@Composable internal fun ScreenTriggerFields(spec: TriggerSpec, change: (TriggerSpec) -> Unit) {
    fun set(key: String, value: String) = change(spec.copy(configuration = spec.configuration + (key to JsonPrimitive(value))))
    val descriptions = mutableListOf<String>()
    fun hint(value: String) { descriptions += value }
    @Composable fun choice(key: String, title: String, default: String, labels: Map<String, String>) {
        val selected = S.text(spec, key, default)
        CapabilityChoice(title, selected, labels.keys.toList(), valueLabel = { labels[it].orEmpty() }) { set(key, it) }
    }
    when (spec.provider) {
        S.ORIENTATION -> {
            FormPreferences { choice("orientation", "目标方向", "ANY", S.orientations) }
            hint("相对于设备自然方向，跟随系统已有方向感知。系统暂停感知时不触发；不代表应用窗口已经旋转。")
        }
        S.STATE -> {
            FormPreferences { choice("state", "触发状态", "ANY", S.states) }
            hint("监听主物理屏幕。AOD 和息屏运行计为息屏，正常点亮计为亮屏。")
        }
        S.DURATION -> {
            FormPreferences { choice("mode", "计时方式", "CONTINUOUS", S.durationModes) }
            Column { EditorField("亮屏时长", S.text(spec, "duration", "1")) { set("duration", it) } }
            FormPreferences { choice("unit", "时间单位", "MINUTES", S.units) }
            hint("连续亮屏在息屏后重新计时；开机累计从系统启动完成后统计，息屏时暂停。AOD 和息屏运行不计入。")
            hint("达到时触发一次。启用或修改规则时已超过时长不补发；计时历史不完整时显示不可用，待下次亮屏或开机恢复。")
        }
        S.UNLOCK -> {
            FormPreferences { choice("mode", "触发方式", "EVERY", S.unlockModes) }
            hint("以系统确认屏幕已解锁为准。首次解锁按本次开机、每位用户分别记录；切换用户、重载模块或之后新增规则不补发。")
        }
        S.HEADSET -> {
            FormPreferences { choice("kind", "耳机类型", "ANY", S.headsetKinds);choice("state", "触发状态", "ANY", S.connections) }
            hint("包含模拟耳机与系统识别为耳机的 USB 音频设备。按设备分别触发，断开时保留设备信息。")
        }
    }
    if (spec.provider in setOf(S.ORIENTATION, S.STATE, S.HEADSET)) hint("启用时不会补发当前状态；重复通知不触发。")
    if (descriptions.isNotEmpty()) HintText(descriptions.joinToString("\n\n"))
}
