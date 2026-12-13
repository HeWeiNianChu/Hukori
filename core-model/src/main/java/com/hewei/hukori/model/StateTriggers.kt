package com.hewei.hukori.model

import kotlinx.serialization.json.*
import java.util.Locale

/** Stable IDs and configuration shared by the editor, catalog and event router. */
object StateTriggers {
    const val MIN_RUNTIME_VERSION = 10
    const val VPN_APPLICATION_RUNTIME_VERSION = 71
    const val WIFI = "system.wifi.state"
    const val WIFI_SIGNAL = "system.wifi.signal"
    const val WIFI_CONNECTION = "system.wifi.connection"
    const val BLUETOOTH = "system.bluetooth.state"
    const val BLUETOOTH_CONNECTION = "system.bluetooth.connection"
    const val LOCATION = "system.location.state"
    const val NFC = "system.nfc.state"
    const val DND = "system.dnd.state"
    const val HOTSPOT = "system.hotspot.state"
    const val TORCH = "system.torch.state"
    const val DARK = "system.appearance.dark"
    const val AIRPLANE = "system.airplane.state"
    const val VPN = "system.vpn.connection"
    const val MOBILE_DATA = "system.mobile_data.state"
    val ids = setOf(WIFI, WIFI_SIGNAL, WIFI_CONNECTION, BLUETOOTH, BLUETOOTH_CONNECTION,
        LOCATION, NFC, DND, HOTSPOT, TORCH, DARK, AIRPLANE, VPN, MOBILE_DATA)
    val connections = setOf(WIFI_CONNECTION, BLUETOOTH_CONNECTION, VPN)
    private data class Entry(val id: String, val name: String, val description: String, val icon: String, val keywords: List<String>)
    private val entries = listOf(
        Entry(WIFI, "Wi-Fi 开关变化", "Wi-Fi 开启或关闭时触发", "Wifi", listOf("WiFi设置", "WLAN", "无线网络")),
        Entry(WIFI_SIGNAL, "Wi-Fi 信号变化", "已连接 Wi-Fi 的信号格数变化时触发，提供等级及 dBm", "NetworkWifi", listOf("WiFi信号变化", "信号等级", "RSSI", "信号强度")),
        Entry(WIFI_CONNECTION, "Wi-Fi 连接变化", "连接或断开 Wi-Fi 时触发，可指定网络名称及 BSSID", "Wifi", listOf("WiFi连接到", "WiFi断开连接", "SSID", "BSSID")),
        Entry(BLUETOOTH, "蓝牙开关变化", "蓝牙开启或关闭时触发", "Bluetooth", listOf("蓝牙设置", "Bluetooth")),
        Entry(BLUETOOTH_CONNECTION, "蓝牙连接变化", "蓝牙设备连接或断开时触发，可指定名称及地址", "BluetoothConnected", listOf("蓝牙连接到", "蓝牙断开设置", "蓝牙断开连接", "设备地址")),
        Entry(LOCATION, "定位开关变化", "系统定位开启或关闭时触发", "LocationOn", listOf("定位设置", "位置", "GPS")),
        Entry(NFC, "NFC 开关变化", "NFC 开启或关闭时触发", "Nfc", listOf("NFC设置", "近场通信")),
        Entry(DND, "勿扰模式变化", "勿扰模式开启或关闭时触发，事件附带具体模式", "DoNotDisturbOn", listOf("免打扰设置", "勿扰设置", "DND")),
        Entry(HOTSPOT, "个人热点开关变化", "共享网络的个人热点开启或关闭时触发", "WifiTethering", listOf("热点设置", "移动热点", "网络共享")),
        Entry(TORCH, "手电筒开关变化", "本机闪光灯开启或全部关闭时触发", "FlashlightOn", listOf("手电筒设置", "闪光灯")),
        Entry(DARK, "深色模式变化", "系统实际切换为深色或浅色外观时触发", "DarkMode", listOf("暗色模式设置", "夜间模式设置", "深色模式设置", "外观")),
        Entry(AIRPLANE, "飞行模式变化", "飞行模式开启或关闭时触发", "AirplanemodeActive", listOf("飞行模式设置", "航空模式")),
        Entry(VPN, "VPN 连接变化", "VPN 连接建立或结束时触发，可指定应用", "VpnKey", listOf("VPN连接", "VPN断开连接", "虚拟专用网络")),
        Entry(MOBILE_DATA, "移动数据开关变化", "用户移动数据开关变化时触发，默认跟随上网卡", "SignalCellularAlt", listOf("移动数据设置", "数据开关", "移动流量", "蜂窝数据", "流量开关", "SIM")),
    )
    val definitions: List<CapabilityDefinition> by lazy { entries.map { e ->
        CapabilityDefinition(id = "builtin.trigger.${e.id.removePrefix("system.")}", kind = CapabilityKind.TRIGGER,
            name = e.name, description = e.description, category = "系统事件", keywords = e.keywords,
            icon = "material:${e.icon}", trigger = TriggerSpec(provider = e.id), script = null, createdAt = 0)
    } }
    fun requiresCurrentRuntime(rules: List<RuleDefinition>, resolve: (CapabilityRef) -> CapabilityDefinition): Boolean =
        rules.any { rule -> rule.triggerInstances().any { trigger ->
            val ref = trigger.component
            if (ref == null) trigger.spec.provider in ids else resolve(ref).trigger?.provider in ids
        } }
    fun title(provider: String) = entries.firstOrNull { it.id == provider }?.name ?: "系统状态变化"
    fun text(spec: TriggerSpec, key: String, default: String = "") =
        (spec.configuration[key] as? JsonPrimitive)?.contentOrNull ?: default
    fun targetLabels(provider: String): Map<String, String> = when (provider) {
        in connections -> linkedMapOf("ANY" to "任意变化", "ON" to "连接时", "OFF" to "断开时")
        DARK -> linkedMapOf("ANY" to "任意变化", "ON" to "切换为深色时", "OFF" to "切换为浅色时")
        else -> linkedMapOf("ANY" to "任意变化", "ON" to "开启时", "OFF" to "关闭时")
    }
    fun summary(spec: TriggerSpec): String = buildList {
        add(if (spec.provider == WIFI_SIGNAL) "信号格数变化时" else targetLabels(spec.provider)[text(spec, "state", "ANY")] ?: "任意变化")
        when (spec.provider) {
            WIFI_CONNECTION -> { text(spec, "ssid").takeIf { it.isNotEmpty() }?.let(::add); text(spec, "bssid").takeIf { it.isNotEmpty() }?.let(::add) }
            BLUETOOTH_CONNECTION -> { text(spec, "deviceName").takeIf { it.isNotEmpty() }?.let(::add); text(spec, "deviceAddress").takeIf { it.isNotEmpty() }?.let(::add) }
            VPN -> add(text(spec, "packageName").ifEmpty { "任意应用" })
            MOBILE_DATA -> add(if (text(spec, "sim", "DEFAULT") == "DEFAULT") "默认上网卡" else "SIM ${(text(spec, "slot", "0").toIntOrNull() ?: 0) + 1}")
        }
    }.joinToString(" / ")
    fun address(value: String) = value.trim().replace('-', ':').uppercase(Locale.ROOT)
    fun ssid(value: String?): String? = value?.let { if (it.length >= 2 && it.first() == '"' && it.last() == '"') it.substring(1, it.length - 1) else it }
        ?.takeUnless { it.isEmpty() || it == "<unknown ssid>" }
    fun validate(spec: TriggerSpec, template: Boolean = false) {
        require(spec.provider in ids)
        val allowed = buildSet {
            if (spec.provider != WIFI_SIGNAL) add("state")
            if (spec.provider == WIFI_CONNECTION) addAll(listOf("ssid", "bssid"))
            if (spec.provider == BLUETOOTH_CONNECTION) addAll(listOf("deviceName", "deviceAddress"))
            if (spec.provider == VPN) add("packageName")
            if (spec.provider == MOBILE_DATA) addAll(listOf("sim", "slot"))
        }
        require(spec.configuration.keys.all { it in allowed }) { "未知触发器参数" }
        spec.configuration.forEach { (key, v) ->
            require(v is JsonPrimitive && v.isString && v.content.length <= 256) { "触发器参数格式不正确：$key" }
            val value = v.content
            if (template && value.startsWith("{{") && value.endsWith("}}")) return@forEach
            when (key) {
                "state" -> require(value in setOf("ANY", "ON", "OFF")) { "请选择触发状态" }
                "packageName" -> require(value.isEmpty() || ApplicationActions.validPackage(value)) { "请选择应用或填写有效包名，留空表示任意应用" }
                "sim" -> require(value in setOf("DEFAULT", "SLOT")) { "请选择 SIM 范围" }
                "slot" -> require(value.toIntOrNull() in 0..7) { "SIM 卡槽应为 1 至 8" }
                "bssid", "deviceAddress" -> require(value.isEmpty() || address(value).matches(Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}"))) { "请输入完整的设备地址" }
            }
        }
    }
    fun matches(spec: TriggerSpec, event: TriggerEvent): Boolean {
        if (spec.provider != event.provider) return false
        fun value(key: String) = (event.values[key] as? JsonPrimitive)?.contentOrNull
        if (spec.provider != WIFI_SIGNAL) {
            val next = (event.values["enabled"] as? JsonPrimitive)?.booleanOrNull ?: return false
            val target = text(spec, "state", "ANY")
            if (target != "ANY" && next != (target == "ON")) return false
        }
        fun exact(key: String, normalize: (String) -> String = { it }): Boolean {
            val expected = text(spec, key)
            if (expected.isEmpty()) return true
            if (event.truncated) return false
            return value(key)?.let { normalize(it) == normalize(expected) } == true
        }
        return when (spec.provider) {
            WIFI_CONNECTION -> exact("ssid") && exact("bssid", ::address)
            BLUETOOTH_CONNECTION -> exact("deviceName") && exact("deviceAddress", ::address)
            VPN -> exact("packageName")
            MOBILE_DATA -> if (text(spec, "sim", "DEFAULT") == "DEFAULT")
                (event.values["defaultDataSim"] as? JsonPrimitive)?.booleanOrNull == true
                else value("slotIndex")?.toIntOrNull() == text(spec, "slot", "0").toIntOrNull()
            else -> true
        }
    }
}
