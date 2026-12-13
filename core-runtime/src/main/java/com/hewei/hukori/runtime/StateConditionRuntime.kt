package com.hewei.hukori.runtime

import com.hewei.hukori.model.StateConditions
import com.hewei.hukori.model.SystemControlPlan
import java.time.ZonedDateTime

/** Pure condition semantics shared by platform bindings and host tests. */
object StateConditionRuntime {
    private object TimeSample
    fun temporal(plan: SystemControlPlan, token: RunToken, now: () -> ZonedDateTime): Boolean {
        token.check()
        val sample = if (token.nativeCondition) token.nativeSamples.getOrPut(TimeSample, now) as ZonedDateTime else now()
        return (plan.content as? StateConditions.TimeSpec ?: throw CapabilityUnavailable("时间配置尚未解析")).matches(sample)
    }
    data class Battery(val level: Int?, val scale: Int?, val status: Int?, val present: Boolean?) {
        fun matches(plan: SystemControlPlan): Boolean {
            if (present != true) throw CapabilityUnavailable("电池状态不可用")
            return when (plan.provider) {
                StateConditions.BATTERY_LEVEL -> {
                    if (level == null || scale == null || scale <= 0 || level !in 0..scale) throw CapabilityUnavailable("电量比例不可用")
                    // Integer cross multiplication preserves fractional percentages and exact equality.
                    plan.compare(level.toLong() * 100.0, plan.int("value").toLong() * scale.toDouble())
                }
                StateConditions.CHARGING -> {
                    if (status !in setOf(2, 3, 4, 5)) throw CapabilityUnavailable("充电状态未知")
                    plan.state(status == 2 || status == 5)
                }
                else -> error("不是电池条件")
            }
        }
    }
    data class CallSlot(val foreground: Int, val background: Int, val coarse: Int? = null)
    fun inCall(slots: List<CallSlot>): Boolean {
        fun active(value: Int) = value in 1..4 // ACTIVE, HOLDING, DIALING, ALERTING
        if (slots.any { active(it.foreground) || active(it.background) || it.coarse == 2 && (it.foreground !in 0..8 || it.background !in 0..8) }) return true
        val unknown = slots.any { slot ->
            val preciseKnown = slot.foreground in 0..8 && slot.background in 0..8
            !preciseKnown
        }
        if (unknown) throw CapabilityUnavailable("无法确认电话前台或保持状态")
        return false
    }
    fun screenOn(displayState: Int, ownOverride: Boolean): Boolean = when (displayState) {
        2, 5 -> !ownOverride // STATE_ON, including keyguard; own panel-off takes precedence.
        1, 3, 4, 6 -> false // OFF / DOZE / DOZE_SUSPEND / ON_SUSPEND (not normal ON)
        else -> throw CapabilityUnavailable("主屏显示状态未知")
    }
}
