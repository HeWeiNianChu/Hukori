package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** One current default-network snapshot through the original mapper, with original local UI state. */
internal class QuickSettingsWifiTileSource(m: SystemBarMembers, source: Class<*>,
    private val networkRead: () -> ((Int) -> Any?)) {
    private val repositoryType = m.type("com.android.systemui.statusbar.pipeline.shared.data.repository.ConnectivityRepositoryImpl")
    private val repository = m.field(source.name, "connectivityRepository")
    private val interactorType = m.type("com.android.systemui.statusbar.pipeline.wifi.domain.interactor.WifiInteractorImpl")
    private val interactor = m.field(source.name, "wifiInteractor")
    private val toggle = m.field(interactorType.name, "wifiToggleState", "kotlinx.coroutines.flow.StateFlow")
    private val stateType = m.type("kotlinx.coroutines.flow.StateFlow")
    private val stateValue = m.method(stateType.name, "getValue", "java.lang.Object")
    private val toggleName = "com.android.systemui.statusbar.pipeline.shared.ui.model.WifiToggleState"
    private val normal = requireNotNull(m.field(toggleName, "Normal", toggleName).get(null))
    private val pausing = requireNotNull(m.field(toggleName, "Pausing", toggleName).get(null))
    private val scanning = requireNotNull(m.field(toggleName, "Scanning", toggleName).get(null))
    private val defaults = QuickSettingsDefaultConnectionSource(m, networkRead)
    private val modelName = "com.android.systemui.statusbar.pipeline.shared.data.model.DefaultConnectionModel"
    private val ethernet = m.field(modelName, "ethernet", "$modelName\$Ethernet")
    private val wifi = m.field(modelName, "wifi", "$modelName\$Wifi")
    private val ethernetDefault = m.field("$modelName\$Ethernet", "isDefault", "boolean")
    private val wifiDefault = m.field("$modelName\$Wifi", "isDefault", "boolean")

    fun flow(source: Any, user: Int): Any {
        val originalRepository = repository.get(source)
        val originalInteractor = interactor.get(source)
        if (!repositoryType.isInstance(originalRepository) || !interactorType.isInstance(originalInteractor))
            throw CapabilityUnavailable("Wi-Fi 磁贴状态来源契约未匹配")
        val local = toggle.get(originalInteractor)
        if (!stateType.isInstance(local)) throw CapabilityUnavailable("Wi-Fi 磁贴交互状态来源未匹配")
        val interaction = stateValue.call(local)
        if (interaction !== normal && interaction !== pausing && interaction !== scanning)
            throw CapabilityUnavailable("Wi-Fi 磁贴交互状态未知")
        return defaults.flow(requireNotNull(originalRepository), user, project = { data ->
            val wired = ethernet.get(data)
            val wireless = wifi.get(data)
            if (wired == null || wireless == null) throw CapabilityUnavailable("Wi-Fi 默认网络模型不完整")
            when {
                ethernetDefault.getBoolean(wired) -> 2
                interaction === pausing -> 1
                interaction === scanning -> 2
                wifiDefault.getBoolean(wireless) -> 2
                else -> 1
            }
        }, validate = {
            if (repository.get(source) !== originalRepository || interactor.get(source) !== originalInteractor ||
                toggle.get(originalInteractor) !== local || stateValue.call(local) !== interaction)
                throw CapabilityUnavailable("Wi-Fi 磁贴来源或交互状态在读取期间变化")
        })
    }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (error: InvocationTargetException) { throw error.targetException }
