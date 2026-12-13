package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.security.MessageDigest
import java.time.LocalTime

/** Minute-based civil time. A window belongs to its start date, including overnight windows. */
@Serializable data class TimeConfiguration(
    val provider: String, val weekdays: List<Int> = (1..7).toList(), val start: Int = 540,
    val end: Int = 600, val count: Int = 1, val mode: String = "COUNT", val intervalMinutes: Int = 1,
) {
    val durationMinutes get() = if(end > start) end - start else end + 1440 - start
    val fingerprint: String by lazy { MessageDigest.getInstance("SHA-256")
        .digest(Wire.json.encodeToString(serializer(), this).toByteArray()).joinToString("") { "%02x".format(it) } }
}

object TimeTriggers {
    const val MIN_RUNTIME_VERSION = 18
    const val AT = "system.time.at"
    const val RANDOM = "system.time.random"
    const val PERIOD = "system.time.period"
    val ids = setOf(AT, RANDOM, PERIOD)
    val weekdays = linkedMapOf("1" to "周一", "2" to "周二", "3" to "周三", "4" to "周四", "5" to "周五", "6" to "周六", "7" to "周日")
    val modes = linkedMapOf("COUNT" to "固定次数", "INTERVAL" to "固定时间间隔")
    val units = linkedMapOf("MINUTES" to "分钟", "HOURS" to "小时")
    private val titles = mapOf(AT to "定时点", RANDOM to "随机时间", PERIOD to "时间段")
    val definitions = ids.map { provider -> CapabilityDefinition(
        id = "builtin.trigger.${provider.removePrefix("system.")}", kind = CapabilityKind.TRIGGER,
        name = title(provider), description = when(provider) {
            AT -> "在选中星期的指定小时和分钟触发"
            RANDOM -> "在选中星期的时间段内随机触发指定次数"
            else -> "在时间段内按固定次数或固定间隔触发"
        }, category = "时间", keywords = listOf("定时", "闹钟", "星期", "时间触发", "随机", "间隔"),
        icon = "material:Timer", trigger = TriggerSpec(provider), script = null, createdAt = 0)
    }
    fun title(provider: String) = titles[provider] ?: "时间触发器"
    fun text(spec: TriggerSpec, key: String, default: String = "") = (spec.configuration[key] as? JsonPrimitive)?.contentOrNull ?: default
    fun timeText(minute: Int) = "%02d:%02d".format(java.util.Locale.ROOT, minute / 60 % 24, minute % 60)
    fun minute(text: String): Int {
        require(text.matches(Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]"))) { "时间应为 00:00 至 23:59" }
        return LocalTime.parse(text).let { it.hour * 60 + it.minute }
    }
    fun parse(spec: TriggerSpec): TimeConfiguration {
        require(spec.provider in ids) { "未知时间触发器" }
        val keys = when(spec.provider) { AT -> setOf("weekdays", "time"); RANDOM -> setOf("weekdays", "start", "end", "count"); else -> setOf("weekdays", "start", "end", "count", "mode", "interval", "unit") }
        require(spec.configuration.keys.all { it in keys }) { "未知时间参数" }
        require(spec.configuration.values.all { it is JsonPrimitive && it.isString && it.content.length <= 128 }) { "时间参数格式不正确" }
        val days = text(spec, "weekdays", "1,2,3,4,5,6,7").split(',').map { it.toIntOrNull() }
        require(days.isNotEmpty() && days.all { it != null && it in 1..7 } && days.distinct().size == days.size) { "请至少选择一个星期，且不能重复" }
        val start = minute(text(spec, if(spec.provider == AT) "time" else "start", "09:00"))
        if(spec.provider == AT) return TimeConfiguration(spec.provider, days.filterNotNull().sorted(), start)
        val end = minute(text(spec, "end", "10:00"))
        require(start != end) { "起始和结束时间不能相同" }
        val mode = if(spec.provider == PERIOD) text(spec, "mode", "COUNT") else "COUNT"
        require(mode in modes) { "请选择有效的排程方式" }
        val duration = if(end > start) end - start else end + 1440 - start
        val count = if(mode == "COUNT") text(spec, "count", "1").toIntOrNull() else 1
        require(count != null && count in 1..duration + 1) { "次数应为 1 至 ${duration + 1}，每分钟最多一次" }
        val unit = text(spec, "unit", "MINUTES")
        require(unit in units) { "间隔单位无效" }
        val amount = if(mode == "INTERVAL") text(spec, "interval", "1").toIntOrNull() else 1
        require(amount != null && amount in 1..1440) { "时间间隔应为正整数" }
        val interval = amount * if(unit == "HOURS") 60 else 1
        require(mode != "INTERVAL" || interval <= 1440) { "时间间隔不能超过 24 小时" }
        return TimeConfiguration(spec.provider, days.filterNotNull().sorted(), start, end, count, mode, if(mode == "INTERVAL") interval else 1)
    }
    fun validate(spec: TriggerSpec, template: Boolean = false) {
        if(template && spec.configuration.values.any { it is JsonPrimitive && it.isString && it.content.startsWith("{{") && it.content.endsWith("}}") }) {
            val allowed = when(spec.provider) { AT -> setOf("weekdays","time"); RANDOM -> setOf("weekdays","start","end","count"); PERIOD -> setOf("weekdays","start","end","count","mode","interval","unit"); else -> error("未知时间触发器") }
            require(spec.configuration.keys.all { it in allowed }) { "未知时间参数" }
            spec.configuration.forEach { (key,raw) ->
                require(raw is JsonPrimitive && raw.isString && raw.content.length <= 128)
                val text = raw.content
                if(text.startsWith("{{") && text.endsWith("}}")) require(text.substring(2,text.length-2).matches(Regex("[a-zA-Z_][a-zA-Z0-9_]*")))
                else when(key) {
                    "time", "start", "end" -> minute(text)
                    "weekdays" -> { val days=text.split(',');require(days.isNotEmpty() && days.distinct().size==days.size && days.all { it in weekdays }) }
                    "count", "interval" -> require(text.toIntOrNull()?.let { it in 1..1440 } == true)
                    "mode" -> require(text in modes)
                    "unit" -> require(text in units)
                }
            }
        } else parse(spec)
    }
    fun summary(spec: TriggerSpec): String = runCatching {
        val c = parse(spec)
        val days = if(c.weekdays.size == 7) "每天" else c.weekdays.joinToString("、") { weekdays.getValue(it.toString()) }
        val time = if(c.provider == AT) timeText(c.start) else "${timeText(c.start)}–${if(c.end < c.start) "次日 " else ""}${timeText(c.end)}"
        val intervalLabel = if (c.intervalMinutes % 60 == 0) " / 每 ${c.intervalMinutes / 60} 小时" else " / 每 ${c.intervalMinutes} 分钟"
        "$days / $time" + when(c.provider) { AT -> ""; RANDOM -> " / 随机 ${c.count} 次"; else -> if(c.mode == "COUNT") " / ${c.count} 次" else intervalLabel }
    }.getOrDefault("请完成时间配置")
}

/** Runtime state is separate from exported rule configuration. Each entry has one bounded window. */
@Serializable data class TimePlanState(
    val ruleId: String, val triggerId: String, val configuration: TimeConfiguration,
    val date: String, val minutes: List<Int>, val cursor: Int = 0,
    val skipped: Long = 0,
)
@Serializable data class TimeScheduleState(val version: Int = 1, val plans: List<TimePlanState> = emptyList())
