package com.hewei.hukori.model

import kotlinx.serialization.json.*

/** Physical display observations, distinct from logical interactive state and window rotation. */
object ScreenTriggers {
    const val MIN_RUNTIME_VERSION = 12
    const val ORIENTATION = "system.orientation.changed"
    const val STATE = "system.screen.state"
    const val DURATION = "system.screen.duration"
    const val UNLOCK = "system.screen.unlocked"
    const val HEADSET = "system.headset.connection"
    val ids = setOf(ORIENTATION, STATE, DURATION, UNLOCK, HEADSET)
    val orientations = linkedMapOf("ANY" to "任意方向变化", "0" to "0°（自然方向）", "90" to "90°", "180" to "180°", "270" to "270°")
    val states = linkedMapOf("ANY" to "任意变化", "ON" to "亮屏时", "OFF" to "息屏时")
    val durationModes = linkedMapOf("CONTINUOUS" to "本次连续亮屏", "BOOT_TOTAL" to "本次开机累计亮屏")
    val units = linkedMapOf("SECONDS" to "秒", "MINUTES" to "分钟", "HOURS" to "小时")
    val unlockModes = linkedMapOf("EVERY" to "每次解锁", "FIRST_BOOT" to "本次开机首次解锁")
    val headsetKinds = linkedMapOf("ANY" to "全部有线耳机", "ANALOG" to "模拟耳机", "USB" to "USB 耳机")
    val connections = linkedMapOf("ANY" to "任意变化", "ON" to "连接时", "OFF" to "断开时")
    private data class Entry(val id: String, val name: String, val description: String, val icon: String, val keywords: List<String>)
    private val entries = listOf(
        Entry(ORIENTATION, "设备方向变化", "系统感知到设备方向改变时触发", "ScreenRotation", listOf("屏幕旋转", "设备旋转", "横屏", "竖屏", "方向")),
        Entry(STATE, "屏幕状态变化", "主屏幕正常点亮或熄灭时触发", "PhoneAndroid", listOf("亮屏", "息屏", "熄屏", "屏幕开启", "屏幕关闭")),
        Entry(DURATION, "亮屏时长达到", "连续或本次开机累计亮屏时长达到指定值时触发", "Timer", listOf("亮屏时间", "亮屏时长", "累计亮屏", "连续亮屏")),
        Entry(UNLOCK, "屏幕解锁", "系统确认用户已解锁屏幕时触发", "LockOpen", listOf("解锁", "启动时首次屏幕解锁", "首次解锁", "开机解锁")),
        Entry(HEADSET, "有线耳机连接变化", "模拟或 USB 耳机连接、断开时触发", "Headphones", listOf("有线耳机", "耳机插入", "耳机拔出", "USB耳机", "USB 耳机", "3.5mm")),
    )
    val definitions by lazy { entries.map { entry -> CapabilityDefinition(
        id = "builtin.trigger.${entry.id.removePrefix("system.")}", kind = CapabilityKind.TRIGGER,
        name = entry.name, description = entry.description, category = "系统事件", keywords = entry.keywords,
        icon = "material:${entry.icon}", trigger = TriggerSpec(provider = entry.id), script = null, createdAt = 0)
    } }
    fun title(provider: String) = entries.firstOrNull { it.id == provider }?.name ?: "屏幕事件"
    fun text(spec: TriggerSpec, key: String, default: String = "") = StateTriggers.text(spec, key, default)
    fun durationMillis(spec: TriggerSpec): Long? = runCatching {
        val amount = text(spec, "duration", "1")
        require(amount.matches(Regex("[0-9]{1,10}")))
        val multiplier = when (text(spec, "unit", "MINUTES")) { "SECONDS" -> 1000L; "MINUTES" -> 60000L; "HOURS" -> 3600000L; else -> error("unit") }
        Math.multiplyExact(amount.toLong(), multiplier).also { require(it in 1000L..31_536_000_000L) }
    }.getOrNull()
    fun summary(spec: TriggerSpec): String = when (spec.provider) {
        ORIENTATION -> orientations[text(spec, "orientation", "ANY")].orEmpty()
        STATE -> states[text(spec, "state", "ANY")].orEmpty()
        DURATION -> "${durationModes[text(spec, "mode", "CONTINUOUS")]} / ${text(spec, "duration", "1")} ${units[text(spec, "unit", "MINUTES")]}"
        UNLOCK -> unlockModes[text(spec, "mode", "EVERY")].orEmpty()
        HEADSET -> "${headsetKinds[text(spec, "kind", "ANY")]} / ${connections[text(spec, "state", "ANY")]}"
        else -> ""
    }
    fun validate(spec: TriggerSpec, template: Boolean = false) {
        val choices: Map<String, Map<String, String>> = when (spec.provider) {
            ORIENTATION -> mapOf("orientation" to orientations)
            STATE -> mapOf("state" to states)
            DURATION -> mapOf("mode" to durationModes, "unit" to units, "duration" to emptyMap())
            UNLOCK -> mapOf("mode" to unlockModes)
            HEADSET -> mapOf("kind" to headsetKinds, "state" to connections)
            else -> error("未知屏幕触发器")
        }
        fun placeholder(value: String) = template && value.startsWith("{{") && value.endsWith("}}")
        require(spec.configuration.keys.all { it in choices }) { "未知触发器参数" }
        spec.configuration.forEach { (key, raw) ->
            require(raw is JsonPrimitive && raw.isString && raw.content.length <= 256) { "触发器参数格式不正确：$key" }
            if (key != "duration" && !placeholder(raw.content)) require(raw.content in choices.getValue(key)) { "请选择有效的触发选项：$key" }
        }
        if (spec.provider == DURATION && !placeholder(text(spec, "duration")) && !placeholder(text(spec, "unit")))
            require(durationMillis(spec) != null) { "亮屏时长应为正整数，范围为 1 秒至 365 天" }
    }
    fun matches(spec: TriggerSpec, event: TriggerEvent): Boolean {
        if (spec.provider != event.provider) return false
        fun value(key: String) = event.values[key] as? JsonPrimitive
        fun state(choices: Map<String, String>): Boolean {
            val enabled = value("enabled")?.booleanOrNull ?: return false
            val selection = text(spec, "state", "ANY")
            return selection in choices && (selection == "ANY" || (selection == "ON") == enabled)
        }
        return when (spec.provider) {
            ORIENTATION -> {
                val old = value("oldOrientation")?.intOrNull ?: return false
                val next = value("orientation")?.intOrNull ?: return false
                old in listOf(0, 90, 180, 270) && next in listOf(0, 90, 180, 270) && old != next &&
                    text(spec, "orientation", "ANY").let { it == "ANY" || it == next.toString() }
            }
            STATE -> state(states)
            DURATION -> value("mode")?.content == text(spec, "mode", "CONTINUOUS") &&
                durationMillis(spec)?.let { it == value("thresholdMillis")?.longOrNull } == true
            UNLOCK -> when (text(spec, "mode", "EVERY")) { "EVERY" -> true; "FIRST_BOOT" -> value("firstInBoot")?.booleanOrNull == true; else -> false }
            HEADSET -> state(connections) && value("kind")?.content.let { kind -> kind in setOf("ANALOG", "USB") && text(spec, "kind", "ANY").let { it == "ANY" || it == kind } }
            else -> false
        }
    }
}
