package com.hewei.hukori.model

import kotlinx.serialization.json.*

/** System appearance, application state and explicit network operations. */
object SystemStateCapabilities {
    const val MIN_RUNTIME_VERSION = 55
    const val DARK = "system.appearance.dark.control"
    const val DARK_MATCH = "system.appearance.dark.match"
    const val ROTATION = "system.display.rotation.set"
    const val ORIENTATION = "system.display.orientation.match"
    const val FOCUS = "system.app.audio_focus.match"
    const val PLAYING = "system.app.audio_playing.match"
    const val CONNECT = "system.wifi.connect"
    const val DISCONNECT = "system.wifi.disconnect"
    const val PLUGGED = "system.battery.plugged.match"
    const val DATA_SIM = "system.sim.default_data.set"
    const val RECENTS = "system.recents.show"
    const val STOP = "system.app.foreground.stop"
    const val RUNNING = "system.app.running.match"
    val applications = setOf(FOCUS, PLAYING, RUNNING)
    val conditions = applications + setOf(DARK_MATCH, ORIENTATION, PLUGGED)
    val actions = setOf(DARK, ROTATION, CONNECT, DISCONNECT, DATA_SIM, RECENTS, STOP)
    val providers = actions + conditions
    val rotationModes = linkedMapOf("AUTO" to "自动旋转", "LOCK_CURRENT" to "锁定当前方向", "TOGGLE" to "切换自动旋转",
        "0" to "0°", "90" to "90°", "180" to "180°", "270" to "270°")
    val orientations = linkedMapOf("PORTRAIT" to "竖屏", "LANDSCAPE" to "横屏", "0" to "0°", "90" to "90°", "180" to "180°", "270" to "270°")
    val simModes = linkedMapOf("SLOT" to "指定 SIM 槽位", "NEXT" to "下一张可用 SIM")
    fun label(key: String, value: String) = when(key) {
        "rotation" -> rotationModes[value] ?: value
        "orientation" -> orientations[value] ?: value
        "selection" -> simModes[value] ?: value
        else -> SystemControls.label(key, value)
    }
    fun definition(provider: String) = definitions.firstOrNull { it.script?.provider == provider }
    fun activeField(provider: String, key: String, values: Map<String, JsonElement>) =
        provider != DATA_SIM || key != "slot" || (values["selection"] as? JsonPrimitive)?.content != "NEXT"
    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false): SystemControlPlan {
        val definition = requireNotNull(definition(node.provider)) { "未知系统状态能力" }
        val fields = definition.parameters.associateBy { it.key }
        val raw = definition.parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
        require(raw.keys.all { it in fields }) { "未知系统状态参数" }
        val values = raw.mapValues { (key, value) ->
            require(value is JsonPrimitive && value.isString && value.content.length <= 8192) { "$key 需要文本" }
            val field = fields.getValue(key)
            if(field.type == ParameterType.CHOICE) require(value.content in field.choices) { "${field.label}无效" }
            value.content
        }
        fun pending(key: String) = deferred && InputReferences.mayDeferValidation(values.getValue(key))
        if(!template && node.provider in applications) SensorCapabilities.validatePackage(values.getValue("packageName"), deferred)
        if(node.provider == CONNECT && !template) {
            if(!pending("networkId")) require(values.getValue("networkId").toIntOrNull()?.let { it >= 0 } == true) { "请选择已保存的 WiFi" }
            if(!pending("ssid")) require(values.getValue("ssid").isNotBlank() && values.getValue("ssid").length <= 128) { "WiFi 名称不能为空或超长" }
        }
        if(node.provider == DATA_SIM && values["selection"] == "SLOT" && !pending("slot"))
            require(values.getValue("slot").toIntOrNull() in 1..32) { "SIM 槽位应为 1 至 32 的整数" }
        return SystemControlPlan(node.provider, node.id, values)
    }
    fun summary(node: ScriptNode): String = runCatching {
        val p = parse(node, deferred = true)
        when(node.provider) {
            in applications -> "${p.text("packageName")} / ${label("state", p.text("state"))}"
            CONNECT -> p.text("ssid")
            DATA_SIM -> if(p.text("selection") == "NEXT") simModes.getValue("NEXT") else "SIM ${p.text("slot") }"
            ROTATION -> label("rotation", p.text("rotation"))
            ORIENTATION -> label("orientation", p.text("orientation"))
            DARK -> label("operation", p.text("operation"))
            in conditions -> label("state", p.text("state"))
            else -> requireNotNull(definition(node.provider)).description
        }
    }.getOrDefault("配置待完善")
    fun output(provider: String) = when(provider) {
        in conditions -> "result：Boolean；状态无法确认时报不可用，取反不会把未知状态变成满足。"
        CONNECT -> "status：CONNECTED / UNCHANGED；networkId、ssid。已观察到目标网络连接，不保证互联网可用。失败、超时和取消不回滚连接。"
        DATA_SIM -> "status：CHANGED / UNCHANGED；subscriptionId、slot（从 1 开始）。已观察到默认上网订阅；不表示互联网可用。"
        STOP -> "status：SUBMITTED；packageName、userId。已提交强行停止请求，保留应用数据。"
        else -> "status：SUBMITTED；系统调用已返回，不代表屏幕或硬件效果已确认。"
    }
    val definitions: List<CapabilityDefinition> by lazy {
        fun text(key: String, label: String, default: String = "") = ParameterField(key, label, defaultValue = JsonPrimitive(default))
        fun choice(key: String, label: String, vararg options: String) = ParameterField(key, label, ParameterType.CHOICE,
            defaultValue = JsonPrimitive(options.first()), choices = options.toList())
        val state = choice("state", "状态是否满足", "ON", "OFF")
        val app = listOf(text("packageName", "应用包名"), state)
        fun item(id: String, name: String, category: String, icon: String, fields: List<ParameterField>, description: String, vararg keywords: String) = CapabilityDefinition(
            id = "builtin.$id", kind = if(id in conditions) CapabilityKind.CONDITION else CapabilityKind.ACTION,
            name = name, category = category, icon = "material:$icon", description = description,
            keywords = listOf(name, category) + keywords, parameters = fields, script = ScriptNode(provider = id), createdAt = 0, outputs = output(id))
        listOf(
            item(DARK, "深色模式开关", "屏幕", "DarkMode", listOf(choice("operation", "操作", "ENABLE", "DISABLE", "TOGGLE")), "更改系统当前明暗外观，保留自动或定时计划。", "夜间模式", "暗色模式"),
            item(DARK_MATCH, "深色模式状态", "屏幕", "DarkMode", listOf(state), "判断系统当前实际深色外观，不以自动计划是否启用代替。", "夜间模式", "浅色模式"),
            item(ROTATION, "设置屏幕旋转", "屏幕", "ScreenRotation", listOf(choice("rotation", "旋转设置", *rotationModes.keys.toTypedArray())), "控制主屏自动旋转或锁定角度。角度相对于设备自然方向。", "自动旋转", "锁定方向"),
            item(ORIENTATION, "屏幕方向", "屏幕", "ScreenRotation", listOf(choice("orientation", "屏幕方向", *orientations.keys.toTypedArray())), "判断主屏实际显示的方向或角度，不读取物理姿态传感器。", "横屏", "竖屏"),
            item(FOCUS, "应用持有音频焦点", "应用", "VolumeUp", app, "判断指定应用当前已获授予的音频焦点；延迟请求或已丢失焦点不满足。", "音频焦点"),
            item(PLAYING, "应用正在播放音频", "应用", "MusicNote", app, "指定应用至少一个播放器处于播放状态时满足；暂停或停止不满足，不保证可闻。", "播放声音"),
            item(CONNECT, "连接 WiFi", "网络", "Wifi", listOf(text("networkId", "已保存网络 ID"), text("ssid", "WiFi 名称")), "连接已保存网络；WiFi 关闭时先开启。最多等待 30 秒确认连接，不保证互联网可用。", "连接无线网络"),
            item(DISCONNECT, "断开 WiFi", "网络", "WifiOff", emptyList(), "断开当前 WiFi，保留 WiFi 开关和网络配置；系统之后可能重新连接。"),
            item(PLUGGED, "充电器已接入", "电池", "Power", listOf(state), "判断有线或无线外部电源是否接入；暂停充电或已充满仍满足。", "插入充电器", "外部电源"),
            item(DATA_SIM, "更改默认上网卡", "网络", "SimCard", listOf(choice("selection", "选择方式", *simModes.keys.toTypedArray()), text("slot", "SIM 槽位（从 1 开始）", "1")), "执行时解析可用 SIM，最多等待 30 秒确认默认订阅。不会开启移动数据或等待互联网连通。", "切换流量卡", "双卡"),
            item(RECENTS, "打开最近任务", "导航", "RecentActors", emptyList(), "显示最近任务界面；连续执行保持打开。", "最新任务", "多任务", "最近应用"),
            item(STOP, "结束当前应用", "应用", "StopCircle", emptyList(), "强行停止当前焦点应用及其全部进程，保留数据；保留桌面、应弦和必要系统组件。", "杀死前台", "关闭前台"),
            item(RUNNING, "应用是否运行", "应用", "Apps", app, "指定应用存在任一真实进程时满足，包含后台服务和缓存进程；只有任务卡片不算。", "应用正在运行")
        )
    }
}
