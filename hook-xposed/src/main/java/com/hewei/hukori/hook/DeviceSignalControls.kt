package com.hewei.hukori.hook

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.Build
import android.os.RemoteException
import android.telephony.TelephonyManager
import android.util.SparseArray
import com.hewei.hukori.model.DeviceAppControls as D
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.RunToken
import java.lang.reflect.Modifier

internal class NfcControls(private val context: Context, access: SystemControlAccess) : SystemStateBinding(access) {
    private val adapter by lazy {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_NFC)) throw CapabilityUnavailable("设备没有 NFC")
        service("nfc", "android.nfc.INfcAdapter").let { HukoriCallTarget(it.api, it.type) }
    }
    private val getState by lazy { adapter.required("getState", Integer.TYPE) }
    private val enable by lazy {
        adapter.optional("enable", java.lang.Boolean.TYPE, String::class.java)?.let { SystemControlAccess.fixed(it, 0, context.packageName) }
            ?: adapter.required("enable", java.lang.Boolean.TYPE)
    }
    private val disable by lazy {
        adapter.optional("disable", java.lang.Boolean.TYPE, java.lang.Boolean.TYPE, String::class.java)?.let { SystemControlAccess.fixed(it, 1, context.packageName) }
            ?: adapter.required("disable", java.lang.Boolean.TYPE, java.lang.Boolean.TYPE)
    }
    override fun read(plan: SystemControlPlan, token: RunToken): Boolean {
        token.check()
        return DeviceSignalValues.nfcEnabled(getState.invokeWithArguments() as Int)
    }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        val current = read(plan, token)
        val wanted = plan.target { current }
        if (current == wanted) return mapOf("status" to "NO_OP", "enabled" to current)
        val call = if (wanted) enable else disable
        token.check()
        val accepted = try {
            if (wanted) call.invokeWithArguments() else call.invokeWithArguments(true)
        } catch (e: RemoteException) {
            throw CapabilityUnavailable("NFC 服务在提交时断开，请求结果未知", e)
        }
        check(accepted == true) { "系统拒绝 NFC 请求" }
        return mapOf("status" to "SUBMITTED", "requestedEnabled" to wanted)
    }
}

internal class PowerMenuControls(access: SystemControlAccess) : SystemStateBinding(access) {
    private val statusBar by lazy { service("statusbar", "com.android.internal.statusbar.IStatusBarService").api }
    private val barType by lazy { access.type("com.android.internal.statusbar.IStatusBar") }
    private val bar by lazy { ApplicationMembers.field(statusBar.javaClass, "mBar") { it == barType } }
    private val policy by lazy {
        val type = access.type("com.android.server.policy.GlobalActionsProvider")
        val field = ApplicationMembers.field(statusBar.javaClass, "mGlobalActionsProvider") { it == type }
        HukoriCallTarget(requireNotNull(field.get(statusBar)), type).required("isGlobalActionsDisabled", java.lang.Boolean.TYPE)
    }
    private val show by lazy { ApplicationMembers.method(barType, "showGlobalActionsMenu", Void.TYPE) }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        check(policy.invokeWithArguments() == false) { "系统策略已禁止电源菜单" }
        val host = bar.get(statusBar) ?: throw CapabilityUnavailable("系统界面尚未连接")
        val request = show
        token.check()
        ApplicationMembers.call(request, host)
        return submitted()
    }
}

internal class RingingControls(access: SystemControlAccess) : SystemStateBinding(access) {
    private val registry by lazy { service("telephony.registry", "com.android.internal.telephony.ITelephonyRegistry").api }
    private val lock by lazy { requireNotNull(ApplicationMembers.field(registry.javaClass, "mRecords") { it == ArrayList::class.java }.get(registry)) }
    private val states by lazy { ApplicationMembers.field(registry.javaClass, "mCallState") { it == IntArray::class.java } }
    override fun read(plan: SystemControlPlan, token: RunToken): Boolean {
        val field = states
        token.check()
        return synchronized(lock) {
            val slots = field.get(registry) as? IntArray ?: throw CapabilityUnavailable("SIM 状态未就绪")
            DeviceSignalValues.ringing(slots)
        }
    }
}

internal class WiredHeadsetControls(access: SystemControlAccess) : SystemStateBinding(access) {
    // Only instantiated by SystemControlService in system_server, where ART disables hidden API
    // enforcement. Keep the status-returning API: getDevices() hides read failures as empty arrays.
    @Suppress("SoonBlockedPrivateApi")
    private val list by lazy {
        AudioManager::class.java.getDeclaredMethod("listAudioDevicePorts", ArrayList::class.java).apply {
            check(Modifier.isStatic(modifiers) && returnType == Integer.TYPE)
            isAccessible = true
        }
    }
    private val describe by lazy { AudioDeviceInfo::class.java.getDeclaredConstructor(access.type("android.media.AudioDevicePort")).apply { isAccessible = true } }
    override fun sampleKey(plan: SystemControlPlan): Any = D.WIRED
    override fun read(plan: SystemControlPlan, token: RunToken): Int {
        val ports = ArrayList<Any>()
        token.check()
        if (list.invoke(null, ports) != 0 || ports.size > 512) throw CapabilityUnavailable("音频输出端口快照不可用")
        var kinds = 0
        for (port in ports) {
            val device = describe.newInstance(port)
            if (device.isSink) kinds = kinds or DeviceSignalValues.headsetKind(device.type)
        }
        return kinds
    }
    override fun matches(plan: SystemControlPlan, value: Any): Boolean {
        val mask = when (plan.text("headset")) { "ANALOG" -> 1; "USB" -> 2; else -> 3 }
        return plan.state(((value as Int) and mask) != 0)
    }
}

@Suppress("DEPRECATION")
internal class WifiSignalControls(private val context: Context, access: SystemControlAccess) : SystemStateBinding(access) {
    private val wifi by lazy { requireNotNull(context.getSystemService(WifiManager::class.java)) { "WiFi 服务未就绪" } }
    private val currentNetwork by lazy {
        val service = service("wifi", "android.net.wifi.IWifiManager")
        HukoriCallTarget(service.api, service.type).required("getCurrentNetwork", android.net.Network::class.java)
    }
    private val networks by lazy { requireNotNull(context.getSystemService(ConnectivityManager::class.java)) { "连接服务未就绪" } }
    private data class Signal(val rssi: Int?)
    override fun sampleKey(plan: SystemControlPlan): Any = D.WIFI
    override fun read(plan: SystemControlPlan, token: RunToken): Any {
        token.check()
        val network = currentNetwork.invokeWithArguments() as? android.net.Network ?: return Signal(null)
        val state = networks.getNetworkInfo(network)?.state ?: throw CapabilityUnavailable("WiFi 网络状态无法确认")
        if (state == NetworkInfo.State.UNKNOWN) throw CapabilityUnavailable("WiFi 网络状态未知")
        if (state != NetworkInfo.State.CONNECTED) return Signal(null)
        val caps = networks.getNetworkCapabilities(network) ?: throw CapabilityUnavailable("WiFi 网络身份无法确认")
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) throw CapabilityUnavailable("连接不是 WiFi 网络")
        val info: WifiInfo? = if (Build.VERSION.SDK_INT >= 29) {
            when (val transport = caps.transportInfo) {
                is WifiInfo -> transport
                null -> wifi.connectionInfo
                else -> throw CapabilityUnavailable("WiFi 网络信息类型未知")
            }
        } else {
            wifi.connectionInfo
        }
        val rssi = info?.rssi ?: throw CapabilityUnavailable("WiFi 信号不可用")
        DeviceSignalValues.requireRssi(rssi)
        if (currentNetwork.invokeWithArguments() != network) throw CapabilityUnavailable("读取信号时 WiFi 连接已变化")
        return Signal(rssi)
    }
    override fun matches(plan: SystemControlPlan, value: Any) = DeviceSignalValues.matchesWifi(plan, (value as Signal).rssi)
}

@Suppress("DEPRECATION")
internal class VpnStateControls(access: SystemControlAccess, private val user: Int) : SystemStateBinding(access) {
    private val vpns by lazy {
        val manager = try { access.type("com.android.server.VpnManagerService") } catch (_: ClassNotFoundException) { null }
        val binder = if (manager != null) service("vpn_management", "android.net.IVpnManager").api
            else service("connectivity", "android.net.IConnectivityManager").api
        val owner = manager ?: access.type("com.android.server.ConnectivityService")
        if (!owner.isInstance(binder)) throw CapabilityUnavailable("VPN 状态源不在本地系统服务")
        ApplicationMembers.field(owner, "mVpns") { it == SparseArray::class.java }.get(binder) as SparseArray<*>
    }
    private val network by lazy { ApplicationMembers.method(access.type("com.android.server.connectivity.Vpn"), "getNetworkInfo", NetworkInfo::class.java) }
    private val packageMethod by lazy { ApplicationMembers.method(access.type("com.android.server.connectivity.Vpn"), "getPackage", String::class.java) }
    private val legacyPackage by lazy { access.type("com.android.internal.net.VpnConfig").getField("LEGACY_VPN").get(null) as String }
    override fun read(plan: SystemControlPlan, token: RunToken): Boolean {
        val read = network
        val users = vpns
        val selected = plan.text("packageName")
        val ownerMethod = if (selected.isEmpty()) null else packageMethod
        val legacy = if (ownerMethod == null) null else legacyPackage
        token.check()
        return synchronized(users) {
            val vpn = users.get(user) ?: throw CapabilityUnavailable("当前用户的 VPN 服务尚未就绪")
            // Vpn owns both mNetworkInfo and the prepared package; NetworkInfo's lock alone
            // cannot prevent pairing a former connection with a newly prepared application.
            synchronized(vpn) {
                val info = ApplicationMembers.call(read, vpn) as? NetworkInfo ?: throw CapabilityUnavailable("VPN 状态未就绪")
                val connected = DeviceSignalValues.vpnConnected(info.state, info.detailedState)
                val owner = if (connected && ownerMethod != null) ApplicationMembers.call(ownerMethod, vpn) as? String else null
                DeviceSignalValues.vpnApplication(connected, owner, selected, legacy)
            }
        }
    }
}

/** Pure interpretations of successful platform reads. Unknown raw values propagate before inversion. */
internal object DeviceSignalValues {
    @Suppress("DEPRECATION")
    fun vpnConnected(state: NetworkInfo.State?, detailedState: NetworkInfo.DetailedState?): Boolean = when (state) {
        NetworkInfo.State.CONNECTED -> true
        NetworkInfo.State.UNKNOWN -> {
            // A newly created Vpn has UNKNOWN + IDLE until its first state update.
            if (detailedState != NetworkInfo.DetailedState.IDLE) throw CapabilityUnavailable("VPN 连接状态未知")
            false
        }
        null -> throw CapabilityUnavailable("VPN 连接状态未知")
        else -> false
    }

    fun vpnApplication(connected: Boolean, preparedPackage: String?, selected: String, legacyPackage: String?): Boolean {
        if (!connected || selected.isEmpty()) return connected
        if (legacyPackage != null && preparedPackage == legacyPackage) return false
        if (preparedPackage == null || !com.hewei.hukori.model.ApplicationActions.validPackage(preparedPackage))
            throw CapabilityUnavailable("已连接 VPN 的应用身份未知")
        return preparedPackage == selected
    }

    fun nfcEnabled(state: Int): Boolean = when (state) {
        NfcAdapter.STATE_ON -> true
        NfcAdapter.STATE_OFF -> false
        else -> throw CapabilityUnavailable("NFC 正在切换或状态未知")
    }

    fun ringing(states: IntArray): Boolean {
        if (states.size !in 1..32) throw CapabilityUnavailable("SIM 快照不完整")
        if (TelephonyManager.CALL_STATE_RINGING in states) return true
        if (states.all { it == TelephonyManager.CALL_STATE_IDLE || it == TelephonyManager.CALL_STATE_OFFHOOK }) return false
        throw CapabilityUnavailable("SIM 来电状态未知")
    }

    fun headsetKind(type: Int): Int = when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> 1
        AudioDeviceInfo.TYPE_USB_HEADSET -> 2
        else -> 0
    }

    fun requireRssi(rssi: Int) {
        if (rssi !in -126..0) throw CapabilityUnavailable("WiFi RSSI 无效")
    }

    fun matchesWifi(plan: SystemControlPlan, rssi: Int?): Boolean {
        if (rssi == null) return false
        return if (plan.text("unit") == "DBM") plan.compare(rssi.toDouble(), plan.number("dbm"))
        else plan.compare(fixedLevel(rssi).toDouble(), plan.number("level"))
    }

    fun fixedLevel(rssi: Int) = (rssi.coerceIn(-100, -55) + 100) * 4 / 45
}
