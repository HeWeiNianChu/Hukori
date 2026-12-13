package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable
data class TouchIdleTriggerSpec(
    val thresholdMillis: Long = 600_000,
    val displays: DisplaySelection = DisplaySelection(DisplayScope.ALL),
) {
    val key: String get() = "$thresholdMillis/${displays.scope.name}/${displays.ids.sorted().joinToString(",")}"
}

object TouchIdleTriggers {
    const val ID = "system.touch.idle"
    const val MIN_RUNTIME_VERSION = 52
    val units = linkedMapOf("SECONDS" to "秒", "MINUTES" to "分钟", "HOURS" to "小时")
    val definition = CapabilityDefinition(id = "builtin.trigger.touch.idle", kind = CapabilityKind.TRIGGER,
        name = "无操作", description = "所选屏幕持续没有触摸事件达到指定时长时触发", category = "系统事件",
        keywords = listOf("无操作", "触摸空闲", "没有点击", "无触摸", "空闲时长"), icon = "material:Timer",
        trigger = TriggerSpec(provider = ID), script = null, createdAt = 0)
    fun text(spec: TriggerSpec, key: String, default: String = "") = StateTriggers.text(spec, key, default)
    fun parse(spec: TriggerSpec): TouchIdleTriggerSpec {
        require(spec.provider == ID)
        require(spec.configuration.keys.all { it in setOf("duration", "unit", "scope", "displayIds") }) { "未知无操作触发器参数" }
        spec.configuration.forEach { (key, value) ->
            require(value is JsonPrimitive && value.isString && value.content.length <= 1024) { "参数格式不正确：$key" }
        }
        val amount = text(spec, "duration", "10")
        require(amount.matches(Regex("[0-9]{1,10}"))) { "无操作时长应为正整数" }
        val multiplier = when(text(spec, "unit", "MINUTES")) {
            "SECONDS" -> 1000L; "MINUTES" -> 60_000L; "HOURS" -> 3_600_000L
            else -> error("请选择有效的时间单位")
        }
        val threshold = Math.multiplyExact(amount.toLong(), multiplier)
        require(threshold in 1000L..31_536_000_000L) { "无操作时长范围为 1 秒至 365 天" }
        val scope = DisplayScope.valueOf(text(spec, "scope", "ALL"))
        val ids = text(spec, "displayIds").split(',').map(String::trim).filter(String::isNotEmpty).toSet()
        val selection = DisplaySelection(scope, if(scope == DisplayScope.SELECTED) ids else emptySet())
        selection.validate()
        return TouchIdleTriggerSpec(threshold, selection)
    }
    fun validate(spec: TriggerSpec, template: Boolean = false) {
        val defaults = mapOf("duration" to "10", "unit" to "MINUTES", "scope" to "ALL", "displayIds" to "physical:0")
        val values = spec.configuration.mapValues { (key, value) ->
            if(template && value is JsonPrimitive && value.isString && value.content.startsWith("{{") && value.content.endsWith("}}"))
                JsonPrimitive(defaults[key] ?: error("未知无操作触发器参数")) else value
        }
        parse(spec.copy(configuration = values))
    }
    fun summary(spec: TriggerSpec): String = "${text(spec,"duration","10")} ${units[text(spec,"unit","MINUTES")].orEmpty()} / " +
        (runCatching { DisplayScope.valueOf(text(spec,"scope","ALL")).label }.getOrNull() ?: "请选择屏幕范围")
    fun matches(spec: TriggerSpec, event: TriggerEvent): Boolean = event.provider == ID && runCatching {
        val config = parse(spec)
        (event.values["configurationKey"] as? JsonPrimitive)?.content == config.key &&
            (event.values["thresholdMillis"] as? JsonPrimitive)?.longOrNull == config.thresholdMillis &&
            ((event.values["idleMillis"] as? JsonPrimitive)?.longOrNull ?: -1) >= config.thresholdMillis
    }.getOrDefault(false)
}
