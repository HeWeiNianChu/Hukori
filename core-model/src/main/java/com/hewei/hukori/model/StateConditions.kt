package com.hewei.hukori.model

import java.time.LocalDate
import java.time.ZonedDateTime
import kotlinx.serialization.json.*

/** On-demand predicates. No listeners, alarms or persistent state belong to these definitions. */
object StateConditions {
    const val MIN_RUNTIME_VERSION = 49
    const val TIME_RANGE = "time.range.match"
    const val CALENDAR = "time.calendar.match"
    const val BATTERY_LEVEL = "system.battery.level.match"
    const val CHARGING = "system.battery.charging.match"
    const val CALL = "system.phone.call.match"
    const val IME = "system.ime.visibility.match"
    const val SCREEN_ON = "system.screen.on.match"
    const val APP = "system.app.installed_enabled.match"
    val temporal = setOf(TIME_RANGE, CALENDAR)
    val providers = temporal + setOf(BATTERY_LEVEL, CHARGING, CALL, IME, SCREEN_ON, APP)
    val calendarModes = linkedMapOf("WEEKDAYS" to "指定星期", "DATE" to "指定日期", "RANGE" to "日期范围")

    sealed interface TimeSpec { fun matches(now: ZonedDateTime): Boolean }
    data class MinuteRange(val start: Int, val end: Int) : TimeSpec {
        override fun matches(now: ZonedDateTime): Boolean {
            val minute = now.hour * 60 + now.minute
            return if (start < end) minute >= start && minute < end else minute >= start || minute < end
        }
    }
    data class Weekdays(val days: Set<Int>) : TimeSpec {
        override fun matches(now: ZonedDateTime) = now.dayOfWeek.value in days
    }
    data class Dates(val start: LocalDate, val end: LocalDate) : TimeSpec {
        override fun matches(now: ZonedDateTime) = now.toLocalDate().let { !it.isBefore(start) && !it.isAfter(end) }
    }
    fun definition(provider: String) = definitions.firstOrNull { it.script?.provider == provider }
    fun values(node: ScriptNode) = requireNotNull(definition(node.provider)).parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
    /** Only the chosen calendar branch resolves references; hidden draft values stay untouched. */
    fun activeField(provider: String, key: String, values: Map<String, JsonElement>): Boolean {
        if (provider != CALENDAR) return true
        val mode = (values["mode"] as? JsonPrimitive)?.content
        return when (key) {
            "weekdays" -> mode == "WEEKDAYS"
            "date" -> mode == "DATE"
            "startDate", "endDate" -> mode == "RANGE"
            else -> true
        }
    }
    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false): SystemControlPlan {
        val fields = requireNotNull(definition(node.provider)).parameters.associateBy { it.key }
        val raw = values(node)
        require(raw.keys.all { it in fields }) { "未知状态条件参数" }
        val values = raw.mapValues { (key, value) ->
            require(value is JsonPrimitive && value.isString && value.content.length <= 8192) { "$key 需要文本" }
            val field = fields.getValue(key)
            if (field.type == ParameterType.CHOICE) require(value.content in field.choices) { "${field.label}无效" }
            value.content
        }
        fun text(key: String) = values.getValue(key)
        fun pending(vararg keys: String) = deferred && keys.any { InputReferences.mayDeferValidation(text(it)) }
        val content: TimeSpec? = when (node.provider) {
            TIME_RANGE -> {
                val start = if (pending("start")) null else minute(text("start"))
                val end = if (pending("end")) null else minute(text("end"))
                if (start != null && end != null) {
                    require(start != end) { "起止时间不能相同" }; MinuteRange(start, end)
                } else null
            }
            CALENDAR -> when (text("mode")) {
                "WEEKDAYS" -> if (pending("weekdays")) null else {
                    val days = text("weekdays").split(',')
                    require(days.isNotEmpty() && days.all { it in (1..7).map(Int::toString) } && days.distinct().size == days.size) { "请至少选择一个星期，且不能重复" }
                    Weekdays(days.map(String::toInt).toSet())
                }
                "DATE" -> if (pending("date")) null else date(text("date")).let { Dates(it, it) }
                else -> {
                    val start = if (pending("startDate")) null else date(text("startDate"))
                    val end = if (pending("endDate")) null else date(text("endDate"))
                    if (start != null && end != null) {
                        require(!end.isBefore(start)) { "结束日期不能早于起始日期" }; Dates(start, end)
                    } else null
                }
            }
            BATTERY_LEVEL -> { if (!pending("value")) require(text("value").toIntOrNull() in 0..100) { "电量阈值应为 0 至 100 的整数" }; null }
            APP -> { if (!template) SensorCapabilities.validatePackage(text("packageName"), deferred); null }
            else -> null
        }
        return SystemControlPlan(node.provider, node.id, values, content)
    }
    fun minute(text: String): Int {
        require(text.matches(Regex("(?:[01][0-9]|2[0-3]):[0-5][0-9]"))) { "时间应为 HH:mm，例如 09:30" }
        return text.substringBefore(':').toInt() * 60 + text.substringAfter(':').toInt()
    }
    fun date(text: String): LocalDate {
        require(text.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))) { "日期应为 YYYY-MM-DD" }
        return try { LocalDate.parse(text).also { require(it.year in 1..9999) } }
        catch (_: IllegalArgumentException) { throw IllegalArgumentException("请输入有效日期（YYYY-MM-DD）") }
        catch (_: java.time.DateTimeException) { throw IllegalArgumentException("请输入有效日期（YYYY-MM-DD）") }
    }
    fun summary(node: ScriptNode): String = runCatching {
        val p = parse(node, deferred = true)
        when (node.provider) {
            TIME_RANGE -> "${p.text("start")} 至 ${p.text("end")}（结束不含）"
            CALENDAR -> when (p.text("mode")) {
                "WEEKDAYS" -> p.text("weekdays").split(',').joinToString(" / ") { TimeTriggers.weekdays[it] ?: it }
                "DATE" -> p.text("date")
                else -> "${p.text("startDate")} 至 ${p.text("endDate")}"
            }
            BATTERY_LEVEL -> "${SystemControls.label("compare", p.text("compare"))} ${p.text("value")}%"
            APP -> p.text("packageName").ifBlank { "请选择应用或输入包名" }
            else -> SystemControls.label("state", p.text("state"))
        }
    }.getOrDefault("配置待完善")

    val definitions: List<CapabilityDefinition> by lazy {
        fun text(key: String, label: String, default: String = "") = ParameterField(key, label, defaultValue = JsonPrimitive(default))
        fun choice(key: String, label: String, vararg options: String) = ParameterField(key, label, ParameterType.CHOICE,
            defaultValue = JsonPrimitive(options.first()), choices = options.toList())
        val state = listOf(choice("state", "状态是否满足", "ON", "OFF"))
        fun item(id: String, name: String, category: String, icon: String, fields: List<ParameterField>, description: String, vararg keywords: String) = CapabilityDefinition(
            id = "builtin.$id", kind = CapabilityKind.CONDITION, name = name, category = category, icon = "material:$icon",
            description = description, keywords = listOf(name, category) + keywords, parameters = fields,
            script = ScriptNode(provider = id), createdAt = 0, outputs = "result：Boolean；状态无法确认时报告不可用")
        listOf(
            item(TIME_RANGE, "当前时间段", "时间", "Schedule", listOf(text("start", "起始时间", "09:00"), text("end", "结束时间", "18:00")),
                "按手机当前时区判断，包含起始分钟，不包含结束分钟；结束早于起始时跨到次日。", "时间范围", "跨午夜"),
            item(CALENDAR, "今天的星期或日期", "时间", "CalendarMonth", listOf(choice("mode", "判断方式", *calendarModes.keys.toTypedArray()),
                text("weekdays", "星期", "1,2,3,4,5"), text("date", "日期", "2026-01-01"), text("startDate", "起始日期", "2026-01-01"), text("endDate", "结束日期", "2026-12-31")),
                "按手机当前时区的今天判断。日期范围包含首尾两天；星期不随其他跨午夜时间条件回溯到前一天。", "周几", "指定星期", "指定日期"),
            item(BATTERY_LEVEL, "电量百分比", "电池", "BatteryStd", listOf(choice("compare", "比较", "LT", "LE", "EQ", "NE", "GE", "GT"), text("value", "电量阈值（0–100）", "20")),
                "比较实际电量比例，不先舍去小数。支持低于、高于、等于及包含等号的比较。", "电量低于", "电量高于"),
            item(CHARGING, "正在充电", "电池", "BatteryChargingFull", state,
                "系统状态为充电中或已充满时满足；已接电但暂停充电不满足。", "充电状态"),
            item(CALL, "正在通话", "电话", "Call", state,
                "任一 SIM 正在拨出、通话或保持时满足；仅来电响铃不满足，不包含应用语音通话。", "电话状态", "拨号"),
            item(IME, "输入法已弹出", "输入", "Keyboard", state,
                "判断当前执行用户在主屏上的系统软键盘是否可见，包含浮动键盘。", "键盘", "输入法可见"),
            item(SCREEN_ON, "屏幕亮着", "屏幕", "PhoneAndroid", state,
                "判断主屏是否普通亮屏，锁屏也算；息屏显示和 AOD 不算，应弦息屏运行时不算亮屏。", "亮屏状态", "屏幕是否亮着"),
            item(APP, "应用已安装且启用", "应用", "Apps", listOf(text("packageName", "应用包名")),
                "检查当前执行用户的指定应用是否已安装且应用级开关已启用；强行停止或未运行不影响结果。", "应用安装", "应用启用", "指定应用")
        )
    }
}
