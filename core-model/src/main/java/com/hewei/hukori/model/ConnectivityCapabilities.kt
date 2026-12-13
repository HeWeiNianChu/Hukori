package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class ConnectivitySwitch(val key: String, val label: String, val icon: String) {
    LOCATION("location", "定位", "LocationOn"), BLUETOOTH("bluetooth", "蓝牙", "Bluetooth"),
    WIFI("wifi", "WiFi", "Wifi"), MOBILE_DATA("mobile_data", "移动数据", "SignalCellularAlt"),
    HOTSPOT("hotspot", "热点", "WifiTethering"), TORCH("torch", "手电筒", "FlashlightOn"),
    AIRPLANE("airplane", "飞行模式", "AirplanemodeActive")
}
@Serializable enum class ConnectivityOperation(val label: String) { ENABLE("开启"), DISABLE("关闭"), TOGGLE("切换") }
@Serializable enum class ConnectivityState(val label: String) { ON("已开启"), OFF("已关闭") }
@Serializable enum class ConnectivitySim(val label: String) { DEFAULT("默认上网卡"), SLOT("指定 SIM 卡槽") }
@Serializable enum class ConnectivityConnection(val label: String) { CONNECTED("已连接"), DISCONNECTED("未连接") }
@Serializable enum class DefaultNetworkState(val label: String) { CONNECTED("已连接"), DISCONNECTED("未连接"), VALIDATED("可上网"), UNVALIDATED("不可上网") }
@Serializable enum class DefaultNetworkType(val label: String) { WIFI("WiFi"), MOBILE("移动网络"), ETHERNET("以太网"), VPN("VPN"), OTHER("其他") }

data class ConnectivityPlan(
    val provider: String,
    val switch: ConnectivitySwitch? = null,
    val operation: ConnectivityOperation? = null,
    val state: ConnectivityState = ConnectivityState.ON,
    val sim: ConnectivitySim = ConnectivitySim.DEFAULT,
    val slot: Int = 0,
    val connection: ConnectivityConnection = ConnectivityConnection.CONNECTED,
    val name: TextMatchSpec = TextMatchSpec(mode = TextMatchMode.EXACT),
    val address: String = "",
    val networkState: DefaultNetworkState = DefaultNetworkState.CONNECTED,
    val networkType: DefaultNetworkType = DefaultNetworkType.WIFI,
) {
    val action get() = operation != null
    /** Filters do not participate in a source snapshot's identity. */
    val sampleKey get() = when {
        provider in ConnectivityCapabilities.networks -> "network"
        switch == ConnectivitySwitch.MOBILE_DATA -> "mobile_data:${sim.name}:$slot"
        switch != null -> switch.key
        else -> provider
    }
}

object ConnectivityCapabilities {
    const val MIN_RUNTIME_VERSION = 28
    const val WIFI_CONNECTION = "system.wifi.connection.match"
    const val BLUETOOTH_CONNECTION = "system.bluetooth.connection.match"
    const val NETWORK_STATE = "system.network.state.match"
    const val NETWORK_TYPE = "system.network.type.match"
    val connections = setOf(WIFI_CONNECTION, BLUETOOTH_CONNECTION)
    val networks = setOf(NETWORK_STATE, NETWORK_TYPE)
    fun control(kind: ConnectivitySwitch) = "system.${kind.key}.control"
    fun match(kind: ConnectivitySwitch) = "system.${kind.key}.match"
    val actions = ConnectivitySwitch.entries.mapTo(linkedSetOf(), ::control)
    val conditions = ConnectivitySwitch.entries.mapTo(linkedSetOf(), ::match) + connections + networks
    val providers = actions + conditions
    fun definition(provider: String) = definitions.firstOrNull { it.script?.provider == provider }
    fun nameKey(provider: String) = if(provider == WIFI_CONNECTION) "ssid" else "deviceName"
    fun addressKey(provider: String) = if(provider == WIFI_CONNECTION) "bssid" else "deviceAddress"
    fun values(node: ScriptNode): Map<String, JsonElement> =
        definition(node.provider)?.parameters.orEmpty().associate { it.key to it.defaultValue } + node.configuration + node.boundParameters

    fun parse(node: ScriptNode, deferred: Boolean = false): ConnectivityPlan {
        require(node.provider in providers) { "未知系统连接能力：${node.provider}" }
        val values = values(node)
        val keys = definition(node.provider)!!.parameters.map { it.key }.toSet()
        require(values.keys.all { it in keys }) { "未知系统连接参数" }
        fun text(key: String, fallback: String = ""): String = values[key]?.let {
            require(it is JsonPrimitive && it.isString && it.content.length <= 8192) { "$key 需要文本" }; it.content
        } ?: fallback
        val kind = ConnectivitySwitch.entries.firstOrNull { node.provider == control(it) || node.provider == match(it) }
        val sim = ConnectivitySim.valueOf(text("sim", "DEFAULT"))
        val slot = text("slot", "0").toIntOrNull() ?: error("请选择 SIM 卡槽")
        require(slot in 0..7) { "SIM 卡槽应为 1 至 8" }
        val name = if(node.provider in connections) TextMatchSpec(
            text(nameKey(node.provider)).lines().filter(String::isNotBlank),
            TextMatchMode.valueOf(text("nameMode", "EXACT")), MatchCombination.valueOf(text("nameCombination", "ANY"))) else TextMatchSpec()
        require(name.patterns.size <= 64 && name.patterns.all { it.length <= 2048 }) { "名称筛选最多 64 条，每条最多 2048 字符" }
        if(name.mode in setOf(TextMatchMode.REGEX_CONTAINS, TextMatchMode.REGEX_FULL)) name.patterns.forEach {
            if(!deferred || !InputReferences.mayDeferValidation(it)) require(runCatching { Regex(it) }.isSuccess) { "名称正则表达式无效" }
        }
        val address = if(node.provider in connections) StateTriggers.address(text(addressKey(node.provider))) else ""
        require(address.isEmpty() || deferred && InputReferences.mayDeferValidation(text(addressKey(node.provider))) ||
            address.matches(Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}"))) { "请输入完整的设备地址" }
        return ConnectivityPlan(node.provider, kind,
            if(node.provider in actions) ConnectivityOperation.valueOf(text("operation", "ENABLE")) else null,
            if(kind != null && node.provider in conditions) ConnectivityState.valueOf(text("state", "ON")) else ConnectivityState.ON,
            sim, slot,
            if(node.provider in connections) ConnectivityConnection.valueOf(text("state", "CONNECTED")) else ConnectivityConnection.CONNECTED,
            name, address,
            if(node.provider == NETWORK_STATE) DefaultNetworkState.valueOf(text("state", "CONNECTED")) else DefaultNetworkState.CONNECTED,
            if(node.provider == NETWORK_TYPE) DefaultNetworkType.valueOf(text("type", "WIFI")) else DefaultNetworkType.WIFI)
    }
    fun resolve(node: ScriptNode, source: InputReferences.Source): ConnectivityPlan {
        if(node.provider !in connections) return parse(node)
        val raw = values(node).toMutableMap()
        for(key in listOf(nameKey(node.provider), addressKey(node.provider))) {
            val input = (raw[key] as? JsonPrimitive)?.content.orEmpty()
            val resolved = InputReferences.resolve(input, source).value
            require(resolved is String) { "$key 的引用结果需要文本" }
            raw[key] = JsonPrimitive(resolved)
        }
        return parse(node.copy(configuration = raw, boundParameters = emptyMap()))
    }
    fun label(provider: String, key: String, value: String): String = when(key) {
        "operation" -> ConnectivityOperation.valueOf(value).label
        "state" -> when(provider) {
            in connections -> ConnectivityConnection.valueOf(value).label
            NETWORK_STATE -> DefaultNetworkState.valueOf(value).label
            else -> ConnectivityState.valueOf(value).label
        }
        "sim" -> ConnectivitySim.valueOf(value).label
        "slot" -> "SIM ${value.toInt() + 1}"
        "type" -> DefaultNetworkType.valueOf(value).label
        "nameMode" -> when(TextMatchMode.valueOf(value)) {
            TextMatchMode.EXACT -> "等于"; TextMatchMode.CONTAINS -> "包含"
            TextMatchMode.REGEX_CONTAINS -> "正则包含"; TextMatchMode.REGEX_FULL -> "正则全匹配"
        }
        "nameCombination" -> if(value == "ALL") "全部满足" else "任一满足"
        else -> value
    }
    fun summary(node: ScriptNode): String = runCatching {
        val p = parse(node, deferred = true)
        buildList {
            add(when { p.action -> p.operation!!.label; p.switch != null -> p.state.label
                p.provider in connections -> p.connection.label; p.provider == NETWORK_STATE -> p.networkState.label
                else -> p.networkType.label })
            if(p.switch == ConnectivitySwitch.MOBILE_DATA) add(if(p.sim == ConnectivitySim.DEFAULT) p.sim.label else "SIM ${p.slot + 1}")
            if(p.name.patterns.isNotEmpty()) add(p.name.patterns.joinToString("、"))
            if(p.address.isNotEmpty()) add(p.address)
        }.joinToString(" / ")
    }.getOrDefault("配置待完善")

    val definitions: List<CapabilityDefinition> by lazy {
        fun choice(key: String, label: String, choices: List<String>, default: String = choices.first()) =
            ParameterField(key, label, ParameterType.CHOICE, defaultValue = JsonPrimitive(default), choices = choices)
        fun definition(id: String, kind: CapabilityKind, name: String, description: String, icon: String,
            fields: List<ParameterField>, keywords: List<String> = emptyList()) = CapabilityDefinition(
            id = "builtin.$id", kind = kind, name = name, description = description, category = "连接与设备",
            icon = "material:$icon", keywords = keywords + listOf("系统", "网络", "开关", name), parameters = fields,
            outputs = if(kind == CapabilityKind.CONDITION) "result：条件判断结果（Boolean）" else "result：请求提交结果（String）",
            script = ScriptNode(provider = id), createdAt = 0)
        buildList {
            ConnectivitySwitch.entries.forEach { kind ->
                val sim = if(kind == ConnectivitySwitch.MOBILE_DATA) listOf(
                    choice("sim", "SIM 范围", ConnectivitySim.entries.map { it.name }),
                    choice("slot", "卡槽", (0..7).map(Int::toString))) else emptyList()
                add(definition(control(kind), CapabilityKind.ACTION, "${kind.label}开关", "开启、关闭或切换${kind.label}，系统接口成功返回后继续执行", kind.icon,
                    listOf(choice("operation", "操作", ConnectivityOperation.entries.map { it.name })) + sim,
                    listOf(kind.key, "开启${kind.label}", "关闭${kind.label}", "切换${kind.label}")))
                add(definition(match(kind), CapabilityKind.CONDITION, "${kind.label}状态", "判断${kind.label}总开关状态；读取失败或状态不确定时报告不可用", kind.icon,
                    listOf(choice("state", "状态", ConnectivityState.entries.map { it.name })) + sim, listOf(kind.key)))
            }
            for(id in connections) {
                val wifi = id == WIFI_CONNECTION
                add(definition(id, CapabilityKind.CONDITION, if(wifi) "WiFi 连接" else "蓝牙设备连接",
                    if(wifi) "判断当前 WiFi 连接，可按 SSID 和 BSSID 筛选" else "判断已配对设备的实际连接，可按系统名称和地址筛选", if(wifi) "Wifi" else "BluetoothConnected",
                    listOf(choice("state", "连接状态", ConnectivityConnection.entries.map { it.name }),
                        ParameterField(nameKey(id), if(wifi) "SSID（每行一条，留空不限）" else "设备名称（每行一条，留空不限）", defaultValue = JsonPrimitive(""), multiline = true),
                        choice("nameMode", "名称匹配方式", TextMatchMode.entries.map { it.name }, "EXACT"),
                        choice("nameCombination", "批量条件", MatchCombination.entries.map { it.name }),
                        ParameterField(addressKey(id), if(wifi) "BSSID（留空不限）" else "设备地址（留空不限）", defaultValue = JsonPrimitive(""))),
                    (if(wifi) listOf("指定 Wi-Fi", "指定 WiFi", "连着 Wi-Fi") else emptyList()) + listOf(if(wifi) "SSID" else "已配对", "连接", "断开", "MAC", "地址")))
            }
            add(definition(NETWORK_STATE, CapabilityKind.CONDITION, "网络连接状态", "判断当前默认网络连接及系统联网验证结果", "NetworkCheck",
                listOf(choice("state", "状态", DefaultNetworkState.entries.map { it.name })), listOf("上网", "联网", "互联网")))
            add(definition(NETWORK_TYPE, CapabilityKind.CONDITION, "当前网络类型", "判断当前默认网络的类型；VPN 按 VPN 判断", "NetworkCheck",
                listOf(choice("type", "网络类型", DefaultNetworkType.entries.map { it.name })), listOf("WiFi", "蜂窝", "移动网络", "VPN", "以太网")))
        }
    }
}
