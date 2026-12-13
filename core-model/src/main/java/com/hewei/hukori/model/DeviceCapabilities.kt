package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class DisplayScope(val label: String) {
    MAIN("主屏"), ALL("全部物理屏幕"), INTERNAL("全部内置屏幕"), EXTERNAL("全部外接屏幕"), SELECTED("指定屏幕")
}
@Serializable data class DisplaySelection(val scope: DisplayScope = DisplayScope.MAIN, val ids: Set<String> = emptySet()) {
    fun validate() { require(ids.size <= 32 && ids.all { it.startsWith("physical:") && it.substringAfter(":").toLongOrNull() != null }) { "屏幕标识应为 physical:数字，最多选择 32 个" }; require(scope != DisplayScope.SELECTED || ids.isNotEmpty()) { "请选择至少一个屏幕" } }
    fun select(displays: List<DeviceDisplay>): List<DeviceDisplay> = displays.filter(::includes)
    fun includes(d: DeviceDisplay): Boolean = when(scope) {
        DisplayScope.MAIN -> d.primary
        DisplayScope.ALL -> true
        DisplayScope.INTERNAL -> d.internal
        DisplayScope.EXTERNAL -> !d.internal
        DisplayScope.SELECTED -> d.id in ids
    }
}
@Serializable data class DeviceDisplay(val id: String, val name: String, val logicalId: Int? = null,
    val physicalId: Long, val primary: Boolean = false, val internal: Boolean = true, val groupId: Int = 0,
    val systemState: Int = 0)
@Serializable enum class ScreenOperation(val label: String) { ENABLE("开启"), DISABLE("关闭") }
@Serializable enum class ScreenRunState(val label: String) { ON("已开启"), OFF("已关闭") }
@Serializable enum class ScreenMatchMode(val label: String) { ALL("全部满足"), ANY("任意满足") }
@Serializable enum class TouchSource(val label: String) { DISPATCHED("系统分发触摸（包含注入）"), RAW_DEVICE("设备原始触摸（排除框架注入）") }
@Serializable enum class DurationUnit(val label: String, val millis: Long) { MILLISECONDS("毫秒", 1), SECONDS("秒", 1000) }
@Serializable enum class DurationComparison(val label: String) {
    GT("大于"), GE("大于等于"), EQ("等于"), NE("不等于"), LE("小于等于"), LT("小于");
    fun matches(value: Long, threshold: Long): Boolean = when(this) { GT -> value > threshold; GE -> value >= threshold; EQ -> value == threshold; NE -> value != threshold; LE -> value <= threshold; LT -> value < threshold }
}
@Serializable data class TouchIdleSpec(val source: TouchSource = TouchSource.DISPATCHED,
    val displays: DisplaySelection = DisplaySelection(DisplayScope.ALL), val unit: DurationUnit = DurationUnit.MILLISECONDS)
@Serializable data class DeviceCapabilityState(val displays: List<DeviceDisplay> = emptyList(), val screenStates: Map<String, ScreenRunState> = emptyMap(),
    val errors: Map<String,String> = emptyMap())

/** Finite, typed native plans. Parsing is performed when preparing a rule, never in a system callback. */
sealed interface DevicePlan {
    data class ScreenControl(val displays: DisplaySelection, val operation: ScreenOperation) : DevicePlan
    data class ScreenMatch(val displays: DisplaySelection, val state: ScreenRunState, val mode: ScreenMatchMode) : DevicePlan
    data object RetiredScreen : DevicePlan
    data class Touch(val spec: TouchIdleSpec, val comparison: DurationComparison? = null, val threshold: Long = 0) : DevicePlan
}

object DeviceCapabilities {
    const val SCREEN_CONTROL = "system.screen.control"
    const val SCREEN_MATCH = "system.screen.match"
    const val TOUCH_READ = "system.touch.idle.read"
    const val TOUCH_MATCH = "system.touch.idle.match"
    val actions = setOf(SCREEN_CONTROL, TOUCH_READ) + LegacyScreenCapabilities.actions
    val conditions = setOf(SCREEN_MATCH, TOUCH_MATCH) + LegacyScreenCapabilities.conditions
    val providers = actions + conditions
    fun definition(provider: String): CapabilityDefinition? = definitions.find { it.script?.provider == provider } ?: LegacyScreenCapabilities.definitions.find { it.script?.provider == provider }
    fun parse(node: ScriptNode): DevicePlan {
        val values = node.configuration + node.boundParameters
        fun text(key: String, default: String = ""): String = values[key]?.let { require(it is JsonPrimitive && it.isString) { "$key 需要文本" }; it.content } ?: default
        fun selection(default: DisplayScope): DisplaySelection {
            val scope = DisplayScope.valueOf(text("scope", default.name))
            val ids = if(scope == DisplayScope.SELECTED) text("displayIds").split(',').map(String::trim).filter(String::isNotEmpty).toSet() else emptySet()
            return DisplaySelection(scope,ids).also { it.validate() }
        }
        return when(node.provider) {
            SCREEN_CONTROL -> DevicePlan.ScreenControl(selection(DisplayScope.MAIN), ScreenOperation.valueOf(text("operation", ScreenOperation.ENABLE.name)))
            SCREEN_MATCH -> DevicePlan.ScreenMatch(selection(DisplayScope.MAIN), ScreenRunState.valueOf(text("state", ScreenRunState.ON.name)),
                ScreenMatchMode.valueOf(text("matchMode", ScreenMatchMode.ALL.name)))
            in LegacyScreenCapabilities.providers -> DevicePlan.RetiredScreen
            TOUCH_READ, TOUCH_MATCH -> {
                val threshold = if(node.provider == TOUCH_MATCH) values["threshold"]?.let {
                    require(it is JsonPrimitive && !it.isString && it.longOrNull != null) { "阈值需要整数" }; it.long
                } ?: 5L else 0L
                require(threshold >= 0) { "阈值不能为负数" }
                DevicePlan.Touch(TouchIdleSpec(TouchSource.valueOf(text("source", TouchSource.DISPATCHED.name)), selection(DisplayScope.ALL),
                    DurationUnit.valueOf(text("unit", DurationUnit.MILLISECONDS.name))),
                    if(node.provider == TOUCH_MATCH) DurationComparison.valueOf(text("comparison", DurationComparison.GE.name)) else null, threshold)
            }
            else -> error("未知设备能力：${node.provider}")
        }
    }
    fun label(key: String, value: String): String = when(key) {
        "scope" -> DisplayScope.valueOf(value).label
        "source" -> TouchSource.valueOf(value).label
        "unit" -> DurationUnit.valueOf(value).label
        "operation" -> ScreenOperation.valueOf(value).label
        "state" -> ScreenRunState.valueOf(value).label
        "matchMode" -> ScreenMatchMode.valueOf(value).label
        "comparison" -> DurationComparison.valueOf(value).label
        else -> value
    }
    val definitions: List<CapabilityDefinition> by lazy {
        fun field(key: String, label: String, default: String) = ParameterField(key, label, defaultValue = JsonPrimitive(default))
        fun choice(key: String, label: String, choices: List<String>, default: String) = ParameterField(key, label, ParameterType.CHOICE, defaultValue = JsonPrimitive(default), choices = choices)
        fun display(default: DisplayScope) = listOf(choice("scope", "显示范围", DisplayScope.entries.map { it.name }, default.name), field("displayIds", "屏幕标识（多个用逗号分隔）", ""))
        val touch = listOf(choice("source", "触摸来源", TouchSource.entries.map { it.name }, TouchSource.DISPATCHED.name)) + display(DisplayScope.ALL) +
            choice("unit", "时间单位", DurationUnit.entries.map { it.name }, DurationUnit.MILLISECONDS.name)
        fun definition(provider: String, kind: CapabilityKind, name: String, description: String, fields: List<ParameterField>) = CapabilityDefinition(
            id = "builtin.$provider", kind = kind, name = name, description = description, category = if(provider.startsWith("system.screen")) "屏幕" else "输入",
            keywords = listOf("息屏", "听剧", "挂机", "不锁屏", "触摸", "空闲", "多屏"), icon = "material:Settings", parameters = fields,
            outputs = if(kind == CapabilityKind.CONDITION) "Boolean" else if(provider == TOUCH_READ) "result：按所选单位取整的空闲时长，可修改输出键" else "result：操作结果",
            script = ScriptNode(source = "", provider = provider), createdAt = 0)
        listOf(
            definition(SCREEN_CONTROL, CapabilityKind.ACTION, "息屏运行", "开启或关闭所选屏幕的息屏运行；自动管理控制状态，不额外保活",
                listOf(choice("operation", "操作", ScreenOperation.entries.map { it.name }, ScreenOperation.ENABLE.name)) + display(DisplayScope.MAIN)),
            definition(SCREEN_MATCH, CapabilityKind.CONDITION, "息屏运行状态", "判断所选屏幕在应弦中的息屏运行状态；异常或离线时报告不可用",
                listOf(choice("state", "状态", ScreenRunState.entries.map { it.name }, ScreenRunState.ON.name)) + display(DisplayScope.MAIN) +
                    choice("matchMode", "多屏判断", ScreenMatchMode.entries.map { it.name }, ScreenMatchMode.ALL.name)),
            definition(TOUCH_READ, CapabilityKind.ACTION, "获取触摸空闲时长", "按需读取最近触摸时间；不含深度休眠，设备原始来源需要原生快照", touch),
            definition(TOUCH_MATCH, CapabilityKind.CONDITION, "触摸空闲时长", "按所选单位取整后比较；等于 5 秒表示 5.000～5.999 秒", touch + listOf(choice("comparison", "比较", DurationComparison.entries.map { it.name }, DurationComparison.GE.name), ParameterField("threshold", "阈值", ParameterType.INTEGER, defaultValue = JsonPrimitive(5))))
        )
    }
}
