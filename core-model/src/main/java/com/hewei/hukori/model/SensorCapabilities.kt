package com.hewei.hukori.model

import kotlinx.serialization.json.*

/** Each state is its own control switch, never a claim about effective hardware access. */
object SensorCapabilities {
    const val MIN_RUNTIME_VERSION = 44
    enum class Sensor(val key: String, val label: String, val icon: String) {
        ALL("all", "全局传感器", "SensorsOff"), APP("app", "应用传感器", "Sensors"),
        MICROPHONE("microphone", "麦克风隐私", "MicOff"), CAMERA("camera", "摄像头隐私", "VideocamOff")
    }
    fun control(sensor: Sensor) = "system.sensor.${sensor.key}.control"
    fun read(sensor: Sensor) = "system.sensor.${sensor.key}.read"
    fun match(sensor: Sensor) = "system.sensor.${sensor.key}.match"
    val actions = Sensor.entries.flatMapTo(linkedSetOf()) { listOf(control(it), read(it)) }
    val conditions = Sensor.entries.mapTo(linkedSetOf(), ::match)
    val providers = actions + conditions
    fun sensor(provider: String) = Sensor.entries.single { provider in setOf(control(it), read(it), match(it)) }
    fun isControl(provider: String) = provider == control(sensor(provider))
    fun definition(provider: String) = definitions.firstOrNull { it.script?.provider == provider }
    fun values(node: ScriptNode) = requireNotNull(definition(node.provider)).parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false): SystemControlPlan {
        val definition = requireNotNull(definition(node.provider)) { "未知传感器能力" }
        val fields = definition.parameters.associateBy { it.key }
        val raw = values(node)
        require(raw.keys.all { it in fields }) { "未知传感器参数" }
        val values = raw.mapValues { (key, value) ->
            require(value is JsonPrimitive && value.isString && value.content.length <= 8192) { "$key 需要文本" }
            if (fields.getValue(key).type == ParameterType.CHOICE) require(value.content in fields.getValue(key).choices) { "${fields.getValue(key).label}无效" }
            value.content
        }
        if (values["user"] == "SPECIFIC") {
            val user = values.getValue("userId")
            if (!deferred || !InputReferences.mayDeferValidation(user)) require(user.toIntOrNull()?.let { it in 0..21474 } == true ||
                sensor(node.provider) == Sensor.APP && ApplicationProfileKey.parse(user) != null) { "用户 ID 或已选资料标识无效" }
        }
        if (!template && sensor(node.provider) == Sensor.APP) validatePackage(values.getValue("packageName"), deferred)
        return SystemControlPlan(node.provider, node.id, values)
    }
    fun validatePackage(value: String, deferred: Boolean = false) {
        if (deferred && InputReferences.mayDeferValidation(value)) return
        require(value.length in 1..255 && value.matches(Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*"))) { "请选择一个应用或填写有效包名" }
    }
    fun selectedUser(plan: SystemControlPlan, current: Int): Int = if (plan.text("user") == "SPECIFIC") plan.text("userId").toInt() else current
    fun label(provider: String, key: String, value: String): String = when (key) {
        "user" -> if (value == "CURRENT") "当前执行用户" else "指定用户"
        "operation" -> when (value) {
            "IDLE" -> "强制限制（IDLE）"; "ACTIVE" -> "强制允许（ACTIVE）"; "RESET" -> "恢复系统管理"
            "ENABLE" -> if (sensor(provider) == Sensor.ALL) "开启 Sensors Off" else "开启隐私保护"
            "DISABLE" -> if (sensor(provider) == Sensor.ALL) "关闭 Sensors Off" else "关闭隐私保护"
            else -> "切换"
        }
        "state" -> when (value) { "IDLE" -> "IDLE"; "ACTIVE" -> "ACTIVE"; "ON" -> "已开启"; else -> "已关闭" }
        else -> value
    }
    fun summary(node: ScriptNode): String = runCatching {
        val p = parse(node, true)
        listOfNotNull(p.values["operation"]?.let { label(node.provider, "operation", it) },
            p.values["state"]?.let { label(node.provider, "state", it) }, p.values["packageName"],
            p.values["user"]?.let { if (it == "SPECIFIC") "用户 ${p.text("userId")}" else "当前执行用户" }).joinToString(" / ")
    }.getOrDefault("配置待完善")
    fun explanation(provider: String) = when (sensor(provider)) {
        Sensor.ALL -> "Sensors Off 是全局传感器关闭开关，影响所有用户。状态只表示此开关，不合并单独的麦克风、摄像头或硬件开关。"
        Sensor.APP -> "按指定用户的应用 UID 管理普通传感器，共享 UID 的应用会一起受影响，不控制摄像头和麦克风。IDLE 也可能来自系统管理，不代表手动禁用；ACTIVE 是强制覆盖，只有恢复系统管理才清除覆盖。"
        else -> "开启隐私保护会关闭对应传感器的软件访问。状态只读取指定用户的软件隐私开关，不合并 Sensors Off、硬件开关或应用权限，也不保证最终可用。"
    }
    val definitions: List<CapabilityDefinition> by lazy {
        fun choice(key: String, label: String, vararg options: String) = ParameterField(key, label, ParameterType.CHOICE,
            defaultValue = JsonPrimitive(options.first()), choices = options.toList())
        buildList {
            Sensor.entries.forEach { sensor ->
                for (mode in listOf("control", "read", "match")) {
                    val provider = "system.sensor.${sensor.key}.$mode"
                    val kind = if (mode == "match") CapabilityKind.CONDITION else CapabilityKind.ACTION
                    val fields = buildList {
                        if (mode == "control") add(if (sensor == Sensor.APP) choice("operation", "操作", "IDLE", "ACTIVE", "RESET") else choice("operation", "操作", "ENABLE", "DISABLE", "TOGGLE"))
                        if (mode == "match") add(if (sensor == Sensor.APP) choice("state", "UID 状态", "IDLE", "ACTIVE") else choice("state", "控制状态", "ON", "OFF"))
                        if (sensor != Sensor.ALL) { add(choice("user", "用户", "CURRENT", "SPECIFIC")); add(ParameterField("userId", "用户 ID", defaultValue = JsonPrimitive("0"))) }
                        if (sensor == Sensor.APP) add(ParameterField("packageName", "应用包名", defaultValue = JsonPrimitive("")))
                    }
                    add(CapabilityDefinition(id = "builtin.$provider", kind = kind,
                        name = when (mode) { "control" -> "${sensor.label}控制"; "read" -> "读取${sensor.label}状态"; else -> "${sensor.label}状态" },
                        description = explanation(provider), category = "传感器", icon = "material:${sensor.icon}",
                        keywords = listOf("传感器", "sensor", "Sensors Off", "隐私", sensor.label, "摄像头", "麦克风"), parameters = fields,
                        outputs = if (kind == CapabilityKind.CONDITION) "result：条件判断结果（Boolean）" else "sensorResult：控制状态及操作结果（Map）",
                        script = ScriptNode(provider = provider), createdAt = 0))
                }
            }
        }
    }
}
