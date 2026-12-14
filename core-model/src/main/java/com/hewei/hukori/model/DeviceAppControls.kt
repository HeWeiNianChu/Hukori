package com.hewei.hukori.model

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** On-demand device state and per-user application management. */
object DeviceAppControls {
    const val MIN_RUNTIME_VERSION = 68
    const val NFC = "system.nfc.control"
    const val POWER_MENU = "system.power.menu.show"
    const val FREEZE = "application.freeze"
    const val UNFREEZE = "application.unfreeze"
    const val STANDBY = "application.standby.set"
    const val REMOVE_TASKS = "application.recent.remove"
    const val NFC_ON = "system.nfc.enabled.match"
    const val RINGING = "system.phone.ringing.match"
    const val WIRED = "system.audio.wired.match"
    const val WIFI = "system.wifi.signal.match"
    const val VPN = "system.vpn.connected.match"
    const val FROZEN = "application.frozen.match"
    const val INACTIVE = "application.standby.match"
    const val HAS_TASK = "application.recent.match"

    val packageChanges = setOf(FREEZE, UNFREEZE, STANDBY)
    val packageConditions = setOf(FROZEN, INACTIVE, HAS_TASK)
    val batchActions = packageChanges + REMOVE_TASKS
    val actions = batchActions + setOf(NFC, POWER_MENU)
    val conditions = packageConditions + setOf(NFC_ON, RINGING, WIRED, WIFI, VPN)
    val providers = actions + conditions

    val definitions: List<CapabilityDefinition> by lazy {
        fun text(key: String, label: String, default: String = "", multiple: Boolean = false) =
            ParameterField(key, label, defaultValue = JsonPrimitive(default), multiline = multiple)
        fun choice(key: String, label: String, vararg values: String) = ParameterField(key, label, ParameterType.CHOICE,
            defaultValue = JsonPrimitive(values.first()), choices = values.toList())
        val state = choice("state", "状态是否满足", "ON", "OFF")
        val packages = text("packages", "应用包名（每行一个）", multiple = true)
        val sets = text("applicationSetIds", "应用集 ID（每行一个）", multiple = true)
        val excludedSets = text("excludedApplicationSetIds", "排除的应用集 ID（每行一个）", multiple = true)
        val single = text("packageName", "应用包名")
        fun item(id: String, name: String, group: String, icon: String, description: String, vararg fields: ParameterField): CapabilityDefinition {
            val kind = if (id in actions) CapabilityKind.ACTION else CapabilityKind.CONDITION
            return CapabilityDefinition(id = "builtin.$id", kind = kind, name = name, category = group, description = description,
                parameters = fields.toList(), script = ScriptNode(provider = id, timeoutMs = 30_000), icon = "material:$icon",
                outputs = output(id), keywords = listOf(name, group), createdAt = 0)
        }
        listOf(
            item(NFC, "NFC 开关", "连接", "Nfc", "设置手机实际 NFC 开关。", choice("operation", "操作", "ENABLE", "DISABLE", "TOGGLE")),
            item(POWER_MENU, "打开电源菜单", "屏幕", "PowerSettingsNew", "请求系统显示电源菜单。"),
            item(FREEZE, "冻结应用", "应用", "Apps", "按所选应用所属用户禁用应用，保留应用数据。", packages, sets),
            item(UNFREEZE, "解冻应用", "应用", "Apps", "重新启用选定的应用，启动时机由用户决定。", packages, sets),
            item(STANDBY, "休眠应用", "应用", "Bedtime", "向系统提交应用待机请求。豁免或近期活动会影响实际待机状态。", packages, sets),
            item(REMOVE_TASKS, "移除最近任务", "应用", "RecentActors", "移除所选应用所属用户的最近任务卡片。全部模式仅作用于当前执行用户，可排除应用并保留可见前台应用。",
                choice("scope", "移除范围", "SELECTED", "ALL"), packages, sets, text("excludedPackages", "排除的应用包名（每行一个）", multiple = true),
                excludedSets, choice("keepVisible", "保留可见前台应用", "ON", "OFF")),
            item(NFC_ON, "NFC 已开启", "连接", "Nfc", "判断 NFC 的稳定开关状态。切换中或硬件不可用时报告错误。", state),
            item(RINGING, "正在来电响铃", "电话", "Call", "任一 SIM 有等待接听的系统来电时满足，包括静音或勿扰时的来电。", state),
            item(WIRED, "已连接有线耳机", "音量", "Headphones", "判断系统识别的模拟或 USB 有线耳机。", choice("headset", "耳机类型", "ANY", "ANALOG", "USB"), state),
            item(WIFI, "WiFi 信号强度", "连接", "Wifi", "读取当前 WiFi 的 RSSI。固定五档在 −100 dBm 及以下为 0 级，在 −55 dBm 及以上为 4 级，中间线性换算并向下取整。",
                choice("unit", "信号单位", "LEVEL", "DBM"), choice("compare", "比较", "GE", "GT", "EQ", "NE", "LT", "LE"),
                text("level", "等级（0–4）", "3"), text("dbm", "信号强度（dBm）", "-70")),
            item(VPN, "VPN 已连接", "连接", "VpnKey", "判断当前用户的 VPN 是否已建立连接，包括分流连接；应用留空表示任意 VPN。", text("packageName", "应用包名（留空为任意应用）"), state),
            item(FROZEN, "应用已冻结", "应用", "Apps", "判断所选应用在其所属用户下是否已被应用级禁用。", single, state),
            item(INACTIVE, "应用处于休眠", "应用", "Bedtime", "读取系统考虑豁免后的实际应用待机状态。", single, state),
            item(HAS_TASK, "最近任务包含应用", "应用", "RecentActors", "判断所选应用所属用户的最近任务中是否存在该应用的卡片。", single, state)
        )
    }

    fun output(id: String): String = when (id) {
        in conditions -> "result（Boolean）。无法确认状态时报告不可用。"
        NFC, POWER_MENU -> "status 表示系统请求已提交或状态已经满足。"
        else -> "status、userId、count 和 items。items 包含逐目标结果和失败原因。"
    }

    fun targetField(provider: String, allTasks: Boolean): String? = when (provider) {
        in packageChanges -> "packages"
        in packageConditions, VPN -> "packageName"
        REMOVE_TASKS -> if (allTasks) "excludedPackages" else "packages"
        else -> null
    }

    fun activeField(provider: String, key: String, values: Map<String, JsonElement>): Boolean = when (provider) {
        WIFI -> when (key) {
            "level" -> values["unit"] == JsonPrimitive("LEVEL")
            "dbm" -> values["unit"] == JsonPrimitive("DBM")
            else -> true
        }
        REMOVE_TASKS -> when (key) {
            "packages", "applicationSetIds" -> values["scope"] == JsonPrimitive("SELECTED")
            "excludedPackages", "excludedApplicationSetIds", "keepVisible" -> values["scope"] == JsonPrimitive("ALL")
            else -> true
        }
        else -> true
    }

    fun parse(node: ScriptNode, deferred: Boolean, template: Boolean): SystemControlPlan {
        val fields = requireNotNull(SystemControls.definition(node.provider)).parameters.associateBy { it.key }
        val raw = SystemControls.values(node)
        require(raw.keys.all(fields::containsKey)) { "未知设备或应用参数" }
        val values = raw.mapValues { (key, value) ->
            require(value is JsonPrimitive && value.isString && value.content.length <= ApplicationActions.MAX_PACKAGE_INPUT_LENGTH) { "$key 的文本无效" }
            value.content
        }
        val activeSetIds = if (node.provider in batchActions && activeField(node.provider, "applicationSetIds", raw)) {
            ApplicationActions.setIds(values["applicationSetIds"].orEmpty(), deferred)
        } else emptyList()
        if (node.provider == REMOVE_TASKS && activeField(node.provider, "excludedApplicationSetIds", raw)) {
            ApplicationActions.setIds(values["excludedApplicationSetIds"].orEmpty(), deferred)
        }
        for ((key, field) in fields) {
            if (!activeField(node.provider, key, raw)) continue
            val value = values.getValue(key)
            if (field.type == ParameterType.CHOICE) require(value in field.choices) { "${field.label}无效" }
            if (deferred && InputReferences.mayDeferValidation(value) && key !in setOf("packages", "excludedPackages", "applicationSetIds", "excludedApplicationSetIds")) continue
            when (key) {
                "packages" -> ApplicationActions.packages(value, deferred, allowEmpty = template || activeSetIds.isNotEmpty())
                "excludedPackages" -> ApplicationActions.packages(value, deferred, allowEmpty = true)
                "packageName" -> if (node.provider == VPN) {
                    require(value.isEmpty() || ApplicationActions.validPackage(value)) { "请选择当前用户的应用或填写有效包名，留空表示任意应用" }
                } else require(template && value.isBlank() || ApplicationReference.validApplication(value)) { "请选择应用或填写有效包名" }
                "level" -> require(value.toIntOrNull() in 0..4) { "WiFi 等级应为 0 至 4 的整数" }
                "dbm" -> require(value.toIntOrNull() in -126..0) { "WiFi 强度应为 −126 至 0 的整数 dBm" }
            }
        }
        return SystemControlPlan(node.provider, node.id, values)
    }

    fun label(key: String, value: String): String = when (key) {
        "scope" -> if (value == "ALL") "全部任务" else "指定应用"
        "unit" -> if (value == "DBM") "dBm" else "固定等级（0–4）"
        "headset" -> when (value) { "ANALOG" -> "模拟耳机"; "USB" -> "USB 耳机"; else -> "全部有线耳机" }
        "keepVisible" -> SystemControls.label("state", value)
        else -> SystemControls.label(key, value)
    }
}
