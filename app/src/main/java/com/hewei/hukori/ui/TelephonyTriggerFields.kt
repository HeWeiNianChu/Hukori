package com.hewei.hukori.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.hewei.hukori.model.ScreenTriggers
import com.hewei.hukori.model.TelephonyTriggers as T
import com.hewei.hukori.model.TriggerSpec
import com.hewei.hukori.ui.design.HukoriDisclosureScene
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.serialization.json.JsonPrimitive

/** Hosted by the shared node draft/page; confirmation never publishes its parent command. */
@Composable internal fun TelephonyTriggerFields(spec: TriggerSpec, change: (TriggerSpec) -> Unit) {
    fun set(key: String, value: String) = change(spec.copy(configuration = spec.configuration + (key to JsonPrimitive(value))))
    @Composable fun choice(key: String, title: String, default: String, labels: Map<String, String>) {
        CapabilityChoice(title, T.text(spec, key, default), labels.keys.toList(), valueLabel = { labels[it].orEmpty() }) { set(key, it) }
    }
    if (spec.provider == T.DURATION) {
        FormFields { EditorField("通话时长", T.text(spec, "duration", "1"), reference = false) { set("duration", it) } }
    }
    FormPreferences {
        if (spec.provider == T.SMS) choice("receptionScope", "接收范围", "NORMAL", T.receptionScopes)
        if (spec.provider in T.directed) choice("direction", "电话方向", "ANY", T.directions)
        if (spec.provider == T.ENDED) choice("endScope", "结束范围", "CONNECTED_ONLY", T.endScopes)
        if (spec.provider == T.DURATION) choice("unit", "时间单位", "MINUTES", ScreenTriggers.units)
        choice("sim", "SIM 卡", "ANY", T.sims)
        HukoriReveal(T.text(spec, "sim", "ANY") == "SLOT", scene = HukoriDisclosureScene.DependentField,
            modifier = Modifier.testTag("telephony_slot_reveal")) {
            choice("slot", "卡槽", "0", (0..7).associate { it.toString() to "SIM ${it + 1}" })
        }
    }
    val meaning = when (spec.provider) {
        T.SMS -> "正常接收在系统过滤后交付短信时触发；包含被拦截会在系统过滤前触发。短信应用收到后再归入垃圾箱，仍计为正常接收。\n\n长短信完整合并后只触发一次，正文保留原文。仅包含文本短信；不包含彩信和数据短信。"
        T.RINGING -> "系统接纳来电并开始响铃时触发，包含静音来电和呼叫等待。被筛选拒绝的来电不计入。"
        T.DIALING -> "去电进入拨号状态时触发，此时对方尚未接听。需要真正接通后执行时，请使用“电话接通”。"
        T.CONNECTED -> "电话真正接通后触发一次。拨号、回铃和点击接听均不算接通；保持后恢复通话不会再次触发。"
        T.ENDED -> "默认仅在已接通的电话实际结束后触发。选择包含未接通的拨打或来电后，取消拨号、未接通和拒接等结束也可匹配。"
        T.MISSED -> "仅在系统明确判定为未接来电时触发，拒接和拦截不计入；不会仅凭响铃后结束推断未接。"
        T.DURATION -> "从真正接通开始计时，保持通话期间计入时长。每通电话达到配置时长后触发一次；拨号等待不计时，实际断开即停止。"
        else -> ""
    }
    val lifecycle = if (spec.provider == T.SMS) "启用后接收新短信，不读取或补发收件箱历史。同一指令同时匹配两种接收范围时只执行一次。"
        else "仅适用于 SIM 卡电话，不包含应用网络通话。新增或修改的触发器从下一通电话生效。"
    HintText("$meaning\n\n$lifecycle\n\n指定卡槽时，无法确认 SIM 信息的事件不会匹配。")
}
