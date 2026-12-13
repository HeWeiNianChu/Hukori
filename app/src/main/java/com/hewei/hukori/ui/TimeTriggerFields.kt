package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme
import com.hewei.hukori.ui.design.HukoriReveal
import com.hewei.hukori.ui.design.HukoriFormSwap

@Composable internal fun TimeTriggerFields(spec: TriggerSpec, change: (TriggerSpec) -> Unit) {
    fun value(key: String, default: String) = TimeTriggers.text(spec,key,default)
    fun set(key: String, text: String) = change(spec.copy(configuration = spec.configuration + (key to JsonPrimitive(text))))
    val selectedDays = value("weekdays", "1,2,3,4,5,6,7").split(',').filter(String::isNotBlank).toSet()
    WeekdayCapsulePicker(selectedDays) { days ->
        set("weekdays", days.sorted().joinToString(","))
    }
    if(spec.provider == TimeTriggers.AT) FormPreferences { TimeMinuteField("时间",value("time","09:00"),"time") { set("time",it) } }
    else {
        FormPreferences {
            TimeMinuteField("起始时间",value("start","09:00"),"start") { set("start",it) }
            TimeMinuteField("结束时间",value("end","10:00"),"end") { set("end",it) }
            if(spec.provider == TimeTriggers.PERIOD) CapabilityChoice("排程方式",value("mode","COUNT"),TimeTriggers.modes.keys.toList(),TimeTriggers.modes::getValue) { set("mode",it) }
        }
        val countMode = spec.provider == TimeTriggers.RANDOM || value("mode","COUNT") == "COUNT"
        HukoriReveal(countMode, scene = HukoriDisclosureScene.FormSection) {
            FormBlocks {
                EditorField("触发次数", value("count", "1"), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), imeAction = ImeAction.Done) { set("count", it) }
                HintText((if(spec.provider == TimeTriggers.RANDOM) "每个区间随机选择不同的整分钟。中途首次启用时，在剩余区间安排完整次数；分钟不足时等待下个完整区间。" else "包含起止、均匀分布；1 次时在起始时刻触发。") + "\n结束早于起始时跨到次日，星期按起始日计算。")
            }
        }
        HukoriReveal(!countMode, scene = HukoriDisclosureScene.FormSection) {
            FormBlocks {
                EditorField("时间间隔", value("interval", "1"), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), imeAction = ImeAction.Next) { set("interval", it) }
                FormPreferences { CapabilityChoice("间隔单位",value("unit","MINUTES"),TimeTriggers.units.keys.toList(),TimeTriggers.units::getValue) { set("unit",it) } }
                HintText("结束早于起始时跨到次日，星期按起始日计算。")
            }
        }
    }
    HintText(TimeTriggers.summary(spec),modifier = Modifier.testTag("time_summary"))
    val error=runCatching { TimeTriggers.parse(spec) }.exceptionOrNull()?.message
    HukoriReveal(error!=null, scene = HukoriDisclosureScene.ValidationMessage) { HintText(error ?: "时间配置无效",true) }
    HintText("关机或运行环境中断期间错过的时刻跳过。上一轮指令未结束时，本轮记录触发并跳过执行。")
}

/** One child draft serves both input and wheel; only its confirmation updates the owning node. */
@Composable internal fun TimeMinuteField(label: String, value: String, key: String, change: (String) -> Unit) {
    var show by rememberSaveable(key) { mutableStateOf(false) }
    var hours by rememberSaveable(key) { mutableStateOf("") }
    var minutes by rememberSaveable(key) { mutableStateOf("") }
    var mode by rememberSaveable(key) { mutableStateOf("WHEEL") }
    BasicComponent(title = label,summary = value,modifier = Modifier.testTag("time_open_$key").formPreferenceInteraction(),onClick = {
        hours = value.substringBefore(':');minutes = value.substringAfter(':',"00");show = true
    })
    val h = hours.toIntOrNull();val m = minutes.toIntOrNull()
    val valid = h != null && h in 0..23 && m != null && m in 0..59 && hours.length in 1..2 && minutes.length in 1..2
    FormDialog(scrollHeader=true, show = show,title = label,onDismissRequest = { show = false }) {
        FormDialogBody(actions={
            Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton("取消",{ show = false },Modifier.weight(1f).testTag("time_cancel_$key"))
                TextButton("确定",{ change(TimeTriggers.timeText(h!! * 60 + m!!));show = false },Modifier.weight(1f).testTag("time_confirm_$key"),
                    enabled = valid,colors = ButtonDefaults.textButtonColorsPrimary())
            }
        }) {
            FormPreferences { CapabilityChoice("设置方式",mode,listOf("WHEEL","INPUT"),{ if(it == "WHEEL") "滚轮" else "输入" }) { next ->
                if (next == "WHEEL" && !valid) {
                    val fallbackHour = value.substringBefore(':').toIntOrNull()?.coerceIn(0, 23) ?: 0
                    val fallbackMinute = value.substringAfter(':', "00").toIntOrNull()?.coerceIn(0, 59) ?: 0
                    hours = (h?.coerceIn(0, 23) ?: fallbackHour).toString()
                    minutes = (m?.coerceIn(0, 59) ?: fallbackMinute).toString()
                }
                mode = next
            } }
            HukoriFormSwap(mode,Modifier.testTag("time_mode_content_$key")) { shown ->
            val active by rememberUpdatedState(show && com.hewei.hukori.ui.design.LocalHukoriContentActive.current)
            if(shown == "WHEEL") Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                NumberPicker(value = h ?: 0,onValueChange = { if(active)hours = it.toString() },range = 0..23,
                    label = { "%02d 时".format(it) },wrapAround = true,modifier = Modifier.weight(1f).testTag("time_hour_wheel_$key"))
                NumberPicker(value = m ?: 0,onValueChange = { if(active)minutes = it.toString() },range = 0..59,
                    label = { "%02d 分".format(it) },wrapAround = true,modifier = Modifier.weight(1f).testTag("time_minute_wheel_$key"))
            } else Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f).testTag("time_hour_input_$key")) {
                    EditorField("小时（0–23）", hours, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), imeAction = ImeAction.Next) { hours = it }
                }
                Column(Modifier.weight(1f).testTag("time_minute_input_$key")) {
                    EditorField("分钟（0–59）", minutes, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), imeAction = ImeAction.Done) { minutes = it }
                }
            }
            }
            HukoriReveal(!valid, scene = HukoriDisclosureScene.ValidationMessage) { HintText("请输入有效小时（0–23）和分钟（0–59）",true) }
        }
    }
}

@Composable private fun WeekdayCapsulePicker(selectedDays: Set<String>, onChange: (Set<String>) -> Unit) {
    val allDays = setOf("1", "2", "3", "4", "5", "6", "7")
    val workdays = setOf("1", "2", "3", "4", "5")
    val weekend = setOf("6", "7")
    val colors = MiuixTheme.colorScheme
    Card(Modifier.fillMaxWidth().formContent(FormContentKind.SECTION), insideMargin = PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("每天" to allDays, "工作日" to workdays, "周末" to weekend).forEach { (label, preset) ->
                    val active = selectedDays == preset
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 36.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (active) colors.primary else colors.secondaryContainer)
                            .semantics { selected = active }
                            .clickable(role = Role.Button) { onChange(preset) }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = label,
                            fontSize = 13.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                            color = if (active) colors.onPrimary else colors.onSecondaryContainer,
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TimeTriggers.weekdays.forEach { (key, label) ->
                    val active = key in selectedDays
                    val short = label.removePrefix("周")
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 40.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (active) colors.primaryContainer else colors.surface)
                            .semantics { selected = active }
                            .clickable(role = Role.Checkbox) {
                                onChange(if (active) selectedDays - key else selectedDays + key)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = short,
                            fontSize = 14.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) colors.onPrimaryContainer else colors.onSurface,
                        )
                    }
                }
            }
        }
    }
}

@Composable internal fun ToastFields(node: ScriptNode, change: (ScriptNode) -> Unit) {
    fun value(key: String, default: String) = (node.configuration[key] as? JsonPrimitive)?.contentOrNull ?: default
    fun set(key: String, text: String) = change(node.copy(configuration = node.configuration + (key to JsonPrimitive(text))))
    FormPreferences { CapabilityChoice("来源",value("source","SYSTEM"),ToastCapability.sources.keys.toList(),ToastCapability.sources::getValue) { set("source",it) } }
    EditorField("文本",value("message",""),multiline = true,reference = true,referenceKey = "toast.message") { set("message",it) }
    FormPreferences { CapabilityChoice("时长",value("duration","SHORT"),ToastCapability.durations.keys.toList(),ToastCapability.durations::getValue) { set("duration",it) } }
    HintText("支持现有上下文和变量文本。短、长时长使用系统标准，实际显示时间由系统控制。")
}
