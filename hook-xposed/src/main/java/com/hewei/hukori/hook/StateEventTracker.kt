package com.hewei.hukori.hook

import com.hewei.hukori.model.StateTriggers as S
import kotlinx.serialization.json.*

/** Serialized by the source worker. No Android objects, timers, polling or wall-clock debounce. */
internal class StateEventTracker(private val accepts: (String) -> Boolean = { true },
    private val emit: (String, Map<String, JsonElement>) -> Unit) {
    private var selected: Set<String> = emptySet()
    private fun active(id: String) = id in selected && accepts(id)
    private val switches = HashMap<String, Boolean>()
    private var wifi: Wifi? = null
    private var wifiKnown = false
    private var signal: Int? = null
    private val bluetooth = LinkedHashMap<String, Device>()
    private val transports = HashMap<String, MutableSet<Int>>()
    private var bluetoothKnown = false
    private var bluetoothDisabled = false
    private val disconnected = LinkedHashSet<String>()
    private val torches = HashMap<String, Boolean>()
    private val data = HashMap<Int, Pair<Int, Boolean>>()
    private var defaultSub = -1
    private val vpns = HashMap<Int, Vpn>()
    data class Vpn(val connected: Boolean, val packageName: String?)
    data class Wifi(val ssid: String?, val bssid: String?)
    data class Device(val address: String, val name: String?)
    fun select(ids: Set<String>) {
        val removed = selected - ids
        removed.forEach { switches.remove(it) }
        if (S.WIFI_CONNECTION !in ids && S.WIFI_SIGNAL !in ids) { wifi = null; wifiKnown = false; signal = null }
        if (S.WIFI_SIGNAL in removed) signal = null
        if (S.BLUETOOTH_CONNECTION in removed) { bluetooth.clear(); transports.clear(); disconnected.clear(); bluetoothDisabled = false; bluetoothKnown = false }
        if (S.TORCH in removed) torches.clear()
        if (S.MOBILE_DATA in removed) { data.clear(); defaultSub = -1 }
        if (S.VPN in removed) vpns.clear()
        selected = ids
    }
    fun seedSwitch(id: String, enabled: Boolean?) { if (active(id) && enabled != null) switches.putIfAbsent(id, enabled) }
    fun change(id: String, enabled: Boolean?, extra: Map<String, JsonElement> = emptyMap(), previous: Boolean? = null) {
        if (!active(id) || enabled == null) return
        val old = switches.put(id, enabled) ?: previous ?: return
        if (old != enabled) send(id, old, enabled, extra)
    }
    private fun send(id: String, old: Boolean, next: Boolean, extra: Map<String, JsonElement> = emptyMap()) {
        if (!active(id)) return
        emit(id, extra + mapOf("oldState" to JsonPrimitive(old), "newState" to JsonPrimitive(next), "enabled" to JsonPrimitive(next)))
    }
    private fun text(value: String?) = value?.let(::JsonPrimitive) ?: JsonNull
    private fun wifiValues(value: Wifi) = mapOf("ssid" to text(value.ssid), "bssid" to text(value.bssid))
    fun seedWifi(value: Wifi?, level: Int?) {
        if (!active(S.WIFI_CONNECTION) && !active(S.WIFI_SIGNAL)) return
        if (!wifiKnown) { wifiKnown = true; wifi = value; signal = if (value == null) null else level }
    }
    fun wifiConnection(connected: Boolean, value: Wifi?, previousConnected: Boolean? = null) {
        if (!active(S.WIFI_CONNECTION) && !active(S.WIFI_SIGNAL)) return
        if (!wifiKnown && previousConnected == null) { seedWifi(if (connected) value else null, null); return }
        val old = wifi
        val wasConnected = if (wifiKnown) old != null else previousConnected == true
        wifiKnown = true
        val next = if (connected) value ?: Wifi(null, null) else null
        if (wasConnected && (!connected || old?.ssid != null && next?.ssid != null && old.ssid != next.ssid)) {
            send(S.WIFI_CONNECTION, true, false, wifiValues(old ?: Wifi(null, null)))
            signal = null
        }
        if (connected && (!wasConnected || old?.ssid != null && next?.ssid != null && old.ssid != next.ssid)) {
            send(S.WIFI_CONNECTION, false, true, wifiValues(requireNotNull(next)))
            signal = null
        }
        wifi = next
        if (!connected) signal = null
    }
    fun wifiSignal(value: Wifi, rssi: Int, level: Int) {
        if (!active(S.WIFI_CONNECTION) && !active(S.WIFI_SIGNAL)) return
        if (!wifiKnown || wifi == null || rssi !in -126..-1 || level < 0) return
        // Roaming updates identity without inventing a disconnect/reconnect.
        wifi = value
        val old = signal
        signal = level
        if (old != null && old != level && active(S.WIFI_SIGNAL))
            emit(S.WIFI_SIGNAL, wifiValues(value) + mapOf("oldLevel" to JsonPrimitive(old), "level" to JsonPrimitive(level), "rssi" to JsonPrimitive(rssi)))
    }
    fun seedBluetooth(devices: Collection<Device>, enabled: Boolean = true) {
        if (!active(S.BLUETOOTH_CONNECTION)) return
        if (bluetoothKnown) return
        bluetoothKnown = true; bluetoothDisabled = !enabled
        devices.take(256).forEach { bluetooth[it.address] = it; transports[it.address] = mutableSetOf(0) }
    }
    fun bluetoothConnection(device: Device, connected: Boolean, transport: Int = 0) {
        if (!active(S.BLUETOOTH_CONNECTION)) return
        val address = device.address
        if (address.isBlank()) return
        val old = bluetooth[address]
        val snapshot = device.copy(name = device.name ?: old?.name)
        if (connected) {
            bluetoothDisabled = false; disconnected.remove(address)
            if (bluetooth.size >= 256 && old == null) return
            bluetooth[address] = snapshot
            val links = transports.getOrPut(address) { mutableSetOf() }
            if (transport != 0) links.remove(0)
            links.add(transport)
            if (old == null) send(S.BLUETOOTH_CONNECTION, false, true, deviceValues(snapshot))
        } else {
            val links = transports[address]
            if (transport == 0 || links == null || 0 in links) links?.clear() else links.remove(transport)
            if (links.isNullOrEmpty()) {
                bluetooth.remove(address); transports.remove(address)
                if (old != null || !bluetoothDisabled && address !in disconnected) send(S.BLUETOOTH_CONNECTION, true, false, deviceValues(snapshot))
                rememberDisconnected(address)
            }
        }
    }
    private fun rememberDisconnected(address: String) {
        if (disconnected.size >= 256) disconnected.remove(disconnected.first())
        disconnected.add(address)
    }
    fun bluetoothOn() { if (active(S.BLUETOOTH_CONNECTION)) bluetoothDisabled = false }
    fun bluetoothOff() {
        if (!active(S.BLUETOOTH_CONNECTION)) return
        bluetooth.values.toList().forEach { send(S.BLUETOOTH_CONNECTION, true, false, deviceValues(it)); rememberDisconnected(it.address) }
        bluetooth.clear(); transports.clear(); bluetoothKnown = true; bluetoothDisabled = true
    }
    private fun deviceValues(d: Device) = mapOf("deviceAddress" to JsonPrimitive(d.address), "deviceName" to text(d.name))
    fun seedTorch(values: Map<String, Boolean>) {
        if (!active(S.TORCH)) return
        var added = false
        values.forEach { (id, enabled) -> if (id !in torches) { torches[id] = enabled; added = true } }
        if (added) switches[S.TORCH] = torches.values.any { it }
    }
    fun torch(id: String, enabled: Boolean?) {
        if (!active(S.TORCH)) return
        if (enabled == null) return // unavailable is not evidence of OFF
        if (id !in torches) { torches[id] = enabled; switches[S.TORCH] = torches.values.any { it }; return }
        torches[id] = enabled
        change(S.TORCH, torches.values.any { it }, mapOf("cameraId" to JsonPrimitive(id)))
    }
    fun seedData(slot: Int, sub: Int, enabled: Boolean, default: Int) { if (!active(S.MOBILE_DATA)) return; defaultSub = default; data.putIfAbsent(slot, sub to enabled) }
    fun data(slot: Int, sub: Int, enabled: Boolean, previous: Boolean?, default: Int) {
        if (!active(S.MOBILE_DATA)) return
        val defaultChanged = defaultSub != -1 && defaultSub != default
        defaultSub = default
        val old = data.put(slot, sub to enabled)
        if (old != null && old.first != sub) return
        val before = old?.second ?: previous ?: return
        if (before != enabled) send(S.MOBILE_DATA, before, enabled, mapOf("slotIndex" to JsonPrimitive(slot),
            "subscriptionId" to JsonPrimitive(sub), "defaultDataSim" to JsonPrimitive(sub == default && !defaultChanged)))
    }
    fun defaultDataChanged(sub: Int) { if (active(S.MOBILE_DATA)) defaultSub = sub }
    fun vpn(user: Int, connected: Boolean, previous: Boolean, packageName: String? = null, previousPackage: String? = null) {
        if (!active(S.VPN)) return
        val old = vpns[user] ?: Vpn(previous, previousPackage)
        val changedOwner = old.connected && connected && old.packageName != null && packageName != null && old.packageName != packageName
        if (old.connected && (!connected || changedOwner))
            send(S.VPN, true, false, mapOf("packageName" to text(old.packageName)))
        if (connected && (!old.connected || changedOwner))
            send(S.VPN, false, true, mapOf("packageName" to text(packageName)))
        vpns[user] = Vpn(connected, if (connected) packageName else null)
    }
}
