package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable

/** Borrows the demo command repository's committed mutable values, never a switcher's replay.
 * The caller binds demo mode, repository identity and user on its main-thread boundaries.
 * No commands, jobs, collectors or listeners are started or stopped by this reader.
 */
internal class QuickSettingsDemoWifiAccess(m: SystemBarMembers) {
    class Snapshot(val enabled: Boolean, val model: Any, val validate: () -> Unit)
    private val name = "com.android.systemui.statusbar.pipeline.wifi.data.repository.demo.DemoWifiRepository"
    private val type = m.type(name)
    private val modelType = m.type("com.android.systemui.statusbar.pipeline.wifi.shared.model.WifiNetworkModel")
    private val mutable = m.type("kotlinx.coroutines.flow.MutableStateFlow")
    private val enabled = m.field(name, "_isWifiEnabled")
    private val network = m.field(name, "_wifiNetwork")
    private val publicEnabled = m.method(name, "isWifiEnabled", "kotlinx.coroutines.flow.StateFlow")
    private val publicNetwork = m.method(name, "getWifiNetwork", "kotlinx.coroutines.flow.StateFlow")
    private val job = m.field(name, "demoCommandJob", "kotlinx.coroutines.Job")
    private val jobType = m.type("kotlinx.coroutines.Job")
    private val active = m.method(jobType.name, "isActive", "boolean")
    private val value = m.method("kotlinx.coroutines.flow.StateFlow", "getValue", "java.lang.Object")
    private fun unavailable(): Nothing = throw CapabilityUnavailable("Wi-Fi 演示来源未运行、状态未知或读取期间已变化")

    fun capture(repository: Any): Snapshot {
        if (repository.javaClass !== type) unavailable()
        val command = job.get(repository)
        val enabledFlow = enabled.get(repository)
        val networkFlow = network.get(repository)
        if (!jobType.isInstance(command) || !mutable.isInstance(enabledFlow) || !mutable.isInstance(networkFlow)) unavailable()
        val isEnabled = value.invoke(enabledFlow) as? Boolean ?: unavailable()
        val model = value.invoke(networkFlow)
        if (!modelType.isInstance(model)) unavailable()
        fun validate() {
            if (job.get(repository) !== command || active.invoke(command) != true ||
                enabled.get(repository) !== enabledFlow || network.get(repository) !== networkFlow ||
                publicEnabled.invoke(repository) !== enabledFlow || publicNetwork.invoke(repository) !== networkFlow ||
                value.invoke(enabledFlow) != isEnabled || value.invoke(networkFlow) !== model) unavailable()
        }
        validate()
        return Snapshot(isEnabled, requireNotNull(model), ::validate)
    }
}
