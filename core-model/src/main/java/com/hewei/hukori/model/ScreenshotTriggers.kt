package com.hewei.hukori.model

import kotlinx.serialization.json.*

/** Screenshot occurrences, independent of the screen power/orientation sources. */
object ScreenshotTriggers {
    const val ID = "system.screenshot"
    const val MIN_RUNTIME_VERSION = 50
    val stages = linkedMapOf("REQUESTED" to "发起截图", "SAVED" to "保存成功")
    val types = setOf("FULL", "REGION", "LONG", "UNKNOWN")
    val definition = CapabilityDefinition(
        id = "builtin.trigger.screenshot", kind = CapabilityKind.TRIGGER, name = "截图事件",
        description = "系统发起截图或截图保存成功时触发", category = "系统事件",
        keywords = listOf("截图", "截屏", "长截图", "区域截图", "屏幕截图"), icon = "material:Screenshot",
        trigger = TriggerSpec(provider = ID), script = null, createdAt = 0,
        outputs = "stage、screenshotType、packageName；保存成功提供 screenshotUri、fileName、width、height。无法确认的字段为 null。")
    fun stage(spec: TriggerSpec) = StateTriggers.text(spec, "stage", "SAVED")
    fun apps(spec: TriggerSpec) = ApplicationTriggers.strings(spec, "apps")
    fun summary(spec: TriggerSpec) = "${stages[stage(spec)].orEmpty()} / " +
        if (spec.textMatchers["packageName"]?.patterns?.any(String::isNotBlank) == true) "包名匹配"
        else ApplicationTargetSelection.summary(spec)
    fun validate(spec: TriggerSpec, template: Boolean = false) {
        require(spec.provider == ID)
        require(spec.configuration.keys.all { it in setOf("stage", "apps", ApplicationTargetSelection.SET_IDS) }) { "未知截图触发器参数" }
        fun placeholder(value: JsonElement?) = template && value is JsonPrimitive && value.isString &&
            value.content.startsWith("{{") && value.content.endsWith("}}")
        if (!placeholder(spec.configuration["stage"])) {
            val value = spec.configuration["stage"]
            require(value == null || value is JsonPrimitive && value.isString) { "请选择有效截图时机" }
            require(stage(spec) in stages) { "请选择有效截图时机" }
        }
        ApplicationTargetSelection.validate(spec, template)
        spec.configuration["apps"]?.takeUnless(::placeholder)?.let { value ->
            require(value is JsonArray && value.size <= 128 && value.all {
                it is JsonPrimitive && it.isString && it.content.length in 1..ApplicationReference.MAX_LENGTH && (ApplicationReference.validApplication(it.content) ||
                    it.content.matches(Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*")))
            }) { "请输入有效应用包名" }
            require(apps(spec).size == value.size) { "应用列表含有重复项" }
        }
    }
    fun matches(spec: TriggerSpec, event: TriggerEvent, applicationMatch: Boolean? = null): Boolean {
        if (event.provider != ID || (event.values["stage"] as? JsonPrimitive)?.contentOrNull != stage(spec)) return false
        val selected = apps(spec)
        return applicationMatch ?: (ApplicationTargetSelection.from(spec).setIds.isEmpty() && (selected.isEmpty() || (event.values["packageName"] as? JsonPrimitive)?.contentOrNull in selected))
    }
    /** A peer may submit only bounded scalar metadata; no caller-controlled producer selection. */
    fun validEvent(event: TriggerEvent): Boolean {
        if (event.provider != ID || event.truncated || event.triggerIds.isNotEmpty() || event.id.length !in 1..128) return false
        val values = event.values
        val strings = setOf("stage", "screenshotType", "packageName", "screenshotUri", "fileName", "requestId")
        val numbers = setOf("displayId", "width", "height", "captureTime")
        if (!values.keys.all { it in strings || it in numbers }) return false
        if (!strings.all { key -> values[key].let { it == null || it == JsonNull || it is JsonPrimitive && it.isString && it.content.length <= if (key == "screenshotUri") 2048 else 256 } }) return false
        if (!numbers.all { key -> values[key].let { it == null || it == JsonNull || it is JsonPrimitive && !it.isString && it.longOrNull?.let { n -> n >= 0 } == true } }) return false
        fun text(key: String) = (values[key] as? JsonPrimitive)?.contentOrNull
        if (text("stage") !in stages || text("screenshotType") !in types) return false
        return if (text("stage") == "SAVED") text("screenshotUri")?.startsWith("content://") == true
            else values["screenshotUri"].let { it == null || it == JsonNull }
    }
}
