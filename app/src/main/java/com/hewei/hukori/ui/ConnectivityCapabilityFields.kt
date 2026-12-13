package com.hewei.hukori.ui

import com.hewei.hukori.ui.design.HukoriDisclosureScene

import androidx.compose.runtime.Composable
import com.hewei.hukori.model.*
import com.hewei.hukori.ui.design.HukoriReveal
import kotlinx.serialization.json.*

@Composable internal fun ConnectivityCapabilityFields(provider: String, values: Map<String, JsonElement>, change: (Map<String, JsonElement>) -> Unit) {
    val definition = requireNotNull(ConnectivityCapabilities.definition(provider))
    val effective = definition.parameters.associate { it.key to it.defaultValue } + values
    fun text(key: String) = (effective[key] as? JsonPrimitive)?.content.orEmpty()
    val fields = definition.parameters.filter { it.key != "slot" && it.key != "nameCombination" }
    ParameterInputs(fields, values, choiceLabel = { key, value -> ConnectivityCapabilities.label(provider, key, value) }, change = change)
    HukoriReveal(definition.parameters.any { it.key == "slot" } && text("sim") == "SLOT", scene = HukoriDisclosureScene.DependentField) {
        ParameterInputs(definition.parameters.filter { it.key == "slot" }, values,
            choiceLabel = { key, value -> ConnectivityCapabilities.label(provider, key, value) }, change = change)
    }
    HukoriReveal(provider in ConnectivityCapabilities.connections && text(ConnectivityCapabilities.nameKey(provider)).lines().count(String::isNotBlank) > 1, scene = HukoriDisclosureScene.DependentField) {
        ParameterInputs(definition.parameters.filter { it.key == "nameCombination" }, values,
            choiceLabel = { key, value -> ConnectivityCapabilities.label(provider, key, value) }, change = change)
    }
    val explanation = when(provider) {
        ConnectivityCapabilities.WIFI_CONNECTION -> "名称和 BSSID 同时填写时须同时满足。未连接表示没有符合筛选的连接；身份隐藏时不会冒充未连接。"
        ConnectivityCapabilities.BLUETOOTH_CONNECTION -> "只判断已配对设备的实际连接，不扫描附近设备。名称优先使用系统别名；名称和地址同时填写时须同时满足。"
        ConnectivityCapabilities.NETWORK_STATE -> "以当前默认网络为准。“可上网”表示系统联网验证通过，不保证每个网站都可访问；没有默认网络时满足“未连接”和“不可上网”。"
        ConnectivityCapabilities.NETWORK_TYPE -> "以当前默认网络为准；VPN 按 VPN 判断，不推测底层承载。没有默认网络时不匹配任何类型。"
        else -> when {
            provider.contains("mobile_data") -> "控制或判断用户移动数据开关，不表示蜂窝网络已建立。默认上网卡随订阅事件更新，指定卡槽没有活动订阅时报告不可用。"
            provider.contains("hotspot") -> "使用系统已保存的热点配置，控制或判断网络共享热点，不包含仅供本地通信的热点。"
            provider.contains("torch") -> "使用默认后置闪光灯。相机占用或状态尚未就绪时报告不可用，不把它当作关闭。"
            provider.contains("location") -> "控制或判断当前执行用户的定位总开关，不获取位置。"
            provider.contains("airplane") -> "控制或判断系统飞行模式设置。系统可能允许飞行模式下单独打开 WiFi 或蓝牙。"
            else -> "以系统实际稳定状态为准。开关切换期间或读取失败时不会当作关闭。"
        }
    }
    HintText(explanation, continuation = if(provider in ConnectivityCapabilities.actions) "系统接口成功返回后继续执行，不等待硬件切换完成。连续切换按提交顺序翻转；状态条件仍以系统实际状态为准。取消不会恢复原状态。" else null)
    val failure = runCatching { ConnectivityCapabilities.parse(ScriptNode(provider = provider, configuration = effective), deferred = true) }.exceptionOrNull()
    com.hewei.hukori.ui.design.HukoriReveal(failure != null, scene = HukoriDisclosureScene.ValidationMessage) { HintText(failure?.message.orEmpty(), true) }
}
