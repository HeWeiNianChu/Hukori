package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Current primary Wi-Fi facts. An unknown RSSI is not a manufactured signal level.
 * Consumers still own the original tracker/model selection and foreground-user checks.
 * Call on the existing owned background job; managers are borrowed and never closed here.
 */
internal class QuickSettingsCurrentWifiAccess(m: SystemBarMembers) {
    data class Connection(val network: Any, val primary: Boolean, val carrierMerged: Boolean,
        val subscriptionId: Int, val level: Int?, val numberOfLevels: Int?)
    data class Snapshot(val enabled: Boolean, val connection: Connection?)
    private val wifiType = m.type("android.net.wifi.WifiManager")
    private val connectivityType = m.type("android.net.ConnectivityManager")
    private val networkType = m.type("android.net.Network")
    private val capabilitiesType = m.type("android.net.NetworkCapabilities")
    private val infoType = m.type("android.net.wifi.WifiInfo")
    private val state = m.method(wifiType.name, "getWifiState", "int")
    private val current = m.method(wifiType.name, "getCurrentNetwork", networkType.name)
    private val capabilities = m.method(connectivityType.name, "getNetworkCapabilities", capabilitiesType.name, networkType.name)
    private val transport = m.method(capabilitiesType.name, "getTransportInfo", "android.net.TransportInfo")
    private val primary = m.method(infoType.name, "isPrimary", "boolean")
    private val merged = m.method(infoType.name, "isCarrierMerged", "boolean")
    private val subscription = m.method(infoType.name, "getSubscriptionId", "int")
    private val rssi = m.method(infoType.name, "getRssi", "int")
    private val signal = m.method(wifiType.name, "calculateSignalLevel", "int", "int")
    private val maximum = m.method(wifiType.name, "getMaxSignalLevel", "int")
    private fun unavailable(): Nothing = throw CapabilityUnavailable("Wi-Fi 当前连接来源未就绪、未知或已变化")

    fun read(wifi: Any, connectivity: Any): Snapshot {
        if (!wifiType.isInstance(wifi) || !connectivityType.isInstance(connectivity)) unavailable()
        val enabledState = state.call(wifi) as Int
        if (enabledState !in 0..3) unavailable()
        val network = current.call(wifi)
        if (network != null && !networkType.isInstance(network)) unavailable()
        val connection = if (network == null) null else {
            val caps = capabilities.call(connectivity, network)
            if (!capabilitiesType.isInstance(caps)) unavailable()
            val info = transport.call(caps)
            if (!infoType.isInstance(info)) unavailable()
            val isPrimary = primary.call(info) as Boolean
            val isMerged = merged.call(info) as Boolean
            val sub = subscription.call(info) as Int
            val strength = rssi.call(info) as Int
            // WifiEntry keeps an earlier/scan-derived level for INVALID_RSSI. Its owner must
            // provide that contract; a fresh platform read alone cannot reconstruct it.
            val level = if (strength == -127) null else signal.call(wifi, strength) as Int
            val levels = if (isMerged && level != null) {
                val max = maximum.call(wifi) as Int
                if (max < 0 || max == Int.MAX_VALUE) unavailable()
                max + 1
            } else null
            Connection(network, isPrimary, isMerged, sub, level, levels)
        }
        if (state.call(wifi) != enabledState || current.call(wifi) != network) unavailable()
        return Snapshot(enabledState == 3, connection)
    }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (failure: InvocationTargetException) { throw failure.targetException }
