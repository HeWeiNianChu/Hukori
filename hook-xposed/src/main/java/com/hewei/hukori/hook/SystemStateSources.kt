package com.hewei.hukori.hook

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.hardware.camera2.CameraManager
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.nfc.NfcAdapter
import android.os.Handler
import android.os.Looper
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.hewei.hukori.model.*
import com.hewei.hukori.model.StateTriggers as S
import com.hewei.hukori.runtime.OccurrenceQueue
import kotlinx.serialization.json.*
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Passive observations. Broadcast state is captured once at receipt; rules use the bounded worker. */
@SuppressLint("MissingPermission")
internal class SystemStateSources(private val context: Context?, private val loader: ClassLoader,
    private val user: () -> Int, private val revision: () -> Long,
    private val emit: (String, Map<String, JsonElement>, Long, Long, Int) -> Unit, private val problem: (String, String?) -> Unit,
    private val stateBroadcastBackend: StateBroadcastBackend? = null) : AutoCloseable {
    companion object {
        private const val WIFI_STATE = "android.net.wifi.WIFI_STATE_CHANGED"
        private const val BT_STATE = "android.bluetooth.adapter.action.STATE_CHANGED"
        private const val BT_CONNECTED = "android.bluetooth.device.action.ACL_CONNECTED"
        private const val BT_DISCONNECTED = "android.bluetooth.device.action.ACL_DISCONNECTED"
        private const val BT_NAME = "android.bluetooth.device.action.NAME_CHANGED"
        private const val BT_ALIAS = "android.bluetooth.device.action.ALIAS_CHANGED"
        private const val NFC_STATE = "android.nfc.action.ADAPTER_STATE_CHANGED"
        private const val AP_STATE = "android.net.wifi.WIFI_AP_STATE_CHANGED"
        private const val DEFAULT_DATA = "android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED"
        val directBroadcasts = setOf(S.LOCATION, S.DND, S.AIRPLANE)
        private val broadcastProviders = mapOf(WIFI_STATE to setOf(S.WIFI), BT_STATE to setOf(S.BLUETOOTH, S.BLUETOOTH_CONNECTION),
            BT_CONNECTED to setOf(S.BLUETOOTH_CONNECTION), BT_DISCONNECTED to setOf(S.BLUETOOTH_CONNECTION),
            BT_NAME to setOf(S.BLUETOOTH_CONNECTION), BT_ALIAS to setOf(S.BLUETOOTH_CONNECTION), NFC_STATE to setOf(S.NFC),
            AP_STATE to setOf(S.HOTSPOT), DEFAULT_DATA to setOf(S.MOBILE_DATA))
        fun dependencies(id: String): Set<String> = when (id) {
            S.WIFI, S.BLUETOOTH, S.BLUETOOTH_CONNECTION, S.NFC, S.HOTSPOT -> setOf(Providers.BROADCAST)
            S.WIFI_CONNECTION, S.WIFI_SIGNAL -> setOf(S.WIFI_CONNECTION)
            S.MOBILE_DATA -> setOf(S.MOBILE_DATA, Providers.BROADCAST)
            else -> setOf(id)
        }
    }
    private val broadcastOwners = ConcurrentHashMap<String, StateBroadcastOwner>()
    private val configurationLock = Any()
    @Volatile private var selected = emptySet<String>()
    @Volatile private var ready = emptySet<String>()
    private val methods = SystemSourceMethods(loader)
    private val scope = SourceEventScope(user, revision)
    @Volatile private var work: OccurrenceQueue<() -> Unit>? = null
    private var stopping = false
    private var sampleStamp: SourceEventScope.Stamp? = null
    private val tracker = StateEventTracker(accepts = { id ->
        sampleStamp?.let { scope.owns(it, id) } == true
    }) { id, values ->
        val stamp = sampleStamp
        if (id in ready && stamp != null) {
            if (scope.owns(stamp, id))
                emit(id, values, stamp.nanos, stamp.revision, stamp.user)
            else stale.incrementAndGet()
        }
    }
    private val received = AtomicLong()
    private val overflow = AtomicLong()
    private val stale = AtomicLong()
    private val failed = AtomicLong()
    fun diagnostics() = mapOf("状态采集已接收" to received.get(), "状态采集队列溢出" to overflow.get(), "过期状态采集" to stale.get(), "状态采集失败" to failed.get())
    private val deviceNames = HashMap<String, String>()
    private val hotspotInterfaces = HashMap<String, Boolean>()
    private var defaultData = -1
    private val ctx get() = requireNotNull(context) { "系统上下文尚未就绪" }
    private val wifi get() = ctx.getSystemService(WifiManager::class.java)
    private val bluetooth get() = ctx.getSystemService(BluetoothManager::class.java)?.adapter
    fun configure(providers: Set<String>): Set<String> {
        if (stopping) {
            check(work?.awaitClosed(1) != false) { "此前的状态采集线程尚未退出" }
            work = null; stopping = false
            synchronized(configurationLock) { scope.invalidate(); selected = emptySet(); ready = emptySet() }
            tracker.select(emptySet()); deviceNames.clear(); hotspotInterfaces.clear(); sampleStamp = null
        }
        val next = providers.intersect(S.ids)
        val added = synchronized(configurationLock) {
            if (next == selected) return emptySet()
            val added = next - selected
            scope.select(next)
            selected = next; ready = ready.intersect(next)
            added
        }
        if (next.isEmpty()) {
            val retired = work; stopping = true
            retired?.close()
            check(retired == null || retired.awaitClosed(2000)) { "状态采集线程尚未退出" }
            work = null; stopping = false
            tracker.select(emptySet()); deviceNames.clear(); hotspotInterfaces.clear(); sampleStamp = null
            return added
        }
        if (work == null && next.isNotEmpty()) work = OccurrenceQueue(512) { it() }
        // Lifecycle transitions must all reach this worker in order. If remove/re-add happens
        // before it runs, the intermediate reset must not be rejected as an old event.
        val queue = requireNotNull(work)
        if (!queue.offer {
            tracker.select(next)
            if (S.BLUETOOTH_CONNECTION !in next) deviceNames.clear()
            if (S.HOTSPOT !in next) hotspotInterfaces.clear()
        }) {
            scope.invalidate()
            synchronized(configurationLock) { ready = emptySet() }
            stopping = true; queue.close()
            error("状态采集队列已满；来源配置尚未生效")
        }
        return added
    }
    fun wantsBroadcast(action: String) = broadcastProviders[action]?.any { it in selected } == true
    fun capture() = scope.capture()
    private fun enqueue(stamp: SourceEventScope.Stamp = scope.activeOrCapture(), action: () -> Unit) {
        val queue = work ?: return
        if (queue.offer {
            if (!scope.owns(stamp)) stale.incrementAndGet()
            else try {
                sampleStamp = stamp
                action()
            } catch (e: Throwable) {
                failed.incrementAndGet(); problem("system.state", "状态采集失败：${e.javaClass.simpleName}")
            } finally { sampleStamp = null }
        }) received.incrementAndGet()
        else { overflow.incrementAndGet(); selected.forEach { problem(it, "状态采集队列已满；有事件未送达") } }
    }
    private fun sourceFailure(id: String, e: Throwable) { problem(id, "状态采集失败：${e.javaClass.simpleName}") }
    fun initialize(added: Set<String>, installed: Set<String>) {
        val stamp = scope.capture()
        enqueue(stamp) {
            added.forEach { id ->
                if (!scope.owns(stamp)) return@enqueue
                if (!scope.owns(stamp, id) || id in ready || id !in selected) return@forEach
                if (!installed.containsAll(dependencies(id))) return@forEach
                try {
                    when (id) {
                        S.WIFI -> tracker.seedSwitch(id, wifiState(requireNotNull(wifi) { "设备未提供 Wi-Fi 服务" }.wifiState))
                        S.BLUETOOTH -> tracker.seedSwitch(id, btState(requireNotNull(bluetooth) { "设备不支持蓝牙" }.state))
                        S.NFC -> tracker.seedSwitch(id, requireNotNull(NfcAdapter.getDefaultAdapter(ctx)) { "设备不支持 NFC" }.isEnabled)
                        in directBroadcasts -> {
                            requireNotNull(broadcastOwners[id]) { "专用广播来源尚未安装" }.initialize()
                            return@forEach // The ordered initial sample establishes readiness.
                        }
                        S.WIFI_CONNECTION, S.WIFI_SIGNAL -> seedWifi()
                        S.BLUETOOTH_CONNECTION -> seedBluetooth()
                        S.HOTSPOT -> {
                            val state = WifiManager::class.java.getDeclaredMethod("getWifiApState").invoke(wifi) as Int
                            tracker.seedSwitch(id, apState(state))
                        }
                        S.DARK -> tracker.seedSwitch(id, night(ctx.resources.configuration.uiMode))
                        S.MOBILE_DATA -> seedMobileData()
                        // VPN reads the actual before/after snapshot. Torch is seeded by initial callback delivery.
                    }
                    synchronized(configurationLock) {
                        if (scope.owns(stamp, id) && id in selected) { ready = ready + id; problem(id, null) }
                    }
                } catch (e: Throwable) {
                    synchronized(configurationLock) { if (scope.owns(stamp, id) && id in selected) sourceFailure(id, e) }
                }
            }
        }
    }
    private fun seedWifi() {
        // Bind even when disconnected so the first live sample only reuses this lookup.
        signalLevel
        val info = wifi?.connectionInfo
        val connected = ctx.getSystemService(ConnectivityManager::class.java)?.getNetworkInfo(ConnectivityManager.TYPE_WIFI)?.isConnected == true
        tracker.seedWifi(if (connected) info?.let(::wifiSnapshot) ?: StateEventTracker.Wifi(null, null) else null,
            if (connected && info != null && info.rssi in -126..-1) level(info.rssi) else null)
    }
    private val alias by lazy {
        try { BluetoothDevice::class.java.getDeclaredMethod("getAlias").apply {
            check(returnType == String::class.java && !java.lang.reflect.Modifier.isStatic(modifiers)); isAccessible = true
        } } catch (_: NoSuchMethodException) { null }
    }
    private fun deviceName(device: BluetoothDevice) = ((alias?.invoke(device) as? String) ?: device.name)?.take(256)
    private fun seedBluetooth() {
        // An empty bonded-device set must not defer the lookup until an ACL event.
        alias
        val adapter = requireNotNull(bluetooth) { "设备不支持蓝牙" }
        val isConnected = BluetoothDevice::class.java.getDeclaredMethod("isConnected").apply { isAccessible = true }
        val devices = adapter.bondedDevices.orEmpty().take(256).map { d ->
            val address = S.address(d.address); val name = deviceName(d)
            if (name != null && (deviceNames.size < 256 || address in deviceNames)) deviceNames[address] = name
            StateEventTracker.Device(address, name) to (isConnected.invoke(d) == true)
        }
        tracker.seedBluetooth(devices.filter { it.second }.map { it.first }, adapter.state == BluetoothAdapter.STATE_ON)
    }
    private fun seedMobileData() {
        defaultData = SubscriptionManager.getDefaultDataSubscriptionId()
        val subscriptions = ctx.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
        val manager = ctx.getSystemService(TelephonyManager::class.java)
        subscriptions.forEach { s -> tracker.seedData(s.simSlotIndex, s.subscriptionId, manager.createForSubscriptionId(s.subscriptionId).isDataEnabled, defaultData) }
    }
    private val signalLevel by lazy {
        try { WifiManager::class.java.getDeclaredMethod("calculateSignalLevel", Int::class.javaPrimitiveType!!).apply {
            check(returnType == Int::class.javaPrimitiveType && !java.lang.reflect.Modifier.isStatic(modifiers)); isAccessible = true
        } } catch (_: NoSuchMethodException) { null }
    }
    private fun level(rssi: Int): Int = signalLevel?.let { it.invoke(requireNotNull(wifi), rssi) as Int } ?: WifiManager.calculateSignalLevel(rssi, 5)
    private fun wifiSnapshot(info: WifiInfo) = StateEventTracker.Wifi(S.ssid(info.ssid), info.bssid?.takeUnless { it == "02:00:00:00:00:00" }?.let(S::address))
    private fun wifiState(value: Int): Boolean? = when (value) { 1 -> false; 3 -> true; else -> null }
    private fun btState(value: Int): Boolean? = when (value) { 10 -> false; 12 -> true; else -> null }
    private fun apState(value: Int): Boolean? = when (value) { 11 -> false; 13 -> true; else -> null }
    private fun night(mode: Int): Boolean? = when (mode and Configuration.UI_MODE_NIGHT_MASK) { Configuration.UI_MODE_NIGHT_NO -> false; Configuration.UI_MODE_NIGHT_YES -> true; else -> null }
    private fun installStateBroadcast(id: String, handles: MutableList<AutoCloseable>) {
        val owner = StateBroadcastOwner(id, user(), scope::capture, { scope.owns(it, id) && id in selected },
            ::stateBroadcastSample, ::stateBroadcastFailure)
        check(broadcastOwners.putIfAbsent(id, owner) == null) { "专用广播来源重复安装：$id" }
        // Cleanup exists before registration, including partial registration failure.
        handles += AutoCloseable {
            owner.close()
            broadcastOwners.remove(id, owner)
        }
        owner.start(stateBroadcastBackend ?: AndroidStateBroadcasts(ctx))
    }
    private fun stateBroadcastSample(owner: StateBroadcastOwner, stamp: SourceEventScope.Stamp,
        value: StateBroadcastValue?, initial: Boolean) {
        enqueue(stamp) {
            if (!owner.active || broadcastOwners[owner.id] !== owner || owner.id !in selected) return@enqueue
            synchronized(configurationLock) {
                if (!scope.owns(stamp, owner.id)) return@enqueue
                ready = ready + owner.id
                problem(owner.id, null)
            }
            if (initial) tracker.seedSwitch(owner.id, value?.enabled)
            else if (value != null) tracker.change(owner.id, value.enabled,
                value.mode?.let { mapOf("mode" to JsonPrimitive(it)) } ?: emptyMap())
        }
    }
    private fun stateBroadcastFailure(owner: StateBroadcastOwner, stamp: SourceEventScope.Stamp, error: Throwable) {
        enqueue(stamp) {
            if (scope.owns(stamp, owner.id) && owner.active && broadcastOwners[owner.id] === owner && owner.id in selected)
                sourceFailure(owner.id, error)
        }
    }
    data class Broadcast(val stamp: SourceEventScope.Stamp, val action: String, val state: Int, val previous: Int, val address: String?, val name: String?, val transport: Int,
        val iface: String?, val apMode: Int, val sub: Int)
    fun captureBroadcast(intent: Intent, senderUid: Int, stamp: SourceEventScope.Stamp): Broadcast? {
        val action = intent.action ?: return null
        if (!wantsBroadcast(action)) return null
        // Only platform producers; app-crafted broadcasts cannot inject device state.
        if (senderUid % 100000 !in setOf(1000, 1001, 1002, 1010, 1027)) return null
        val device = if (action in setOf(BT_CONNECTED, BT_DISCONNECTED, BT_NAME, BT_ALIAS)) {
            @Suppress("DEPRECATION") val d = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE); d
        } else null
        val stateKey = when (action) { WIFI_STATE, AP_STATE -> "wifi_state"; NFC_STATE -> "android.nfc.extra.ADAPTER_STATE"; else -> BluetoothAdapter.EXTRA_STATE }
        val previousKey = if (action == WIFI_STATE || action == AP_STATE) "previous_wifi_state" else BluetoothAdapter.EXTRA_PREVIOUS_STATE
        return Broadcast(stamp, action, intent.getIntExtra(stateKey, -1), intent.getIntExtra(previousKey, -1), device?.address?.let(S::address),
            intent.getStringExtra(BluetoothDevice.EXTRA_NAME)?.take(256), intent.getIntExtra("android.bluetooth.device.extra.TRANSPORT", 0),
            intent.getStringExtra("android.net.wifi.extra.WIFI_AP_INTERFACE_NAME")?.take(128), intent.getIntExtra("android.net.wifi.extra.WIFI_AP_MODE", -1),
            intent.getIntExtra("subscription", -1))
    }
    fun broadcast(value: Broadcast) {
        enqueue(value.stamp) {
            if (broadcastProviders[value.action]?.none { it in selected && scope.owns(value.stamp, it) } != false) return@enqueue
            when (value.action) {
                WIFI_STATE -> tracker.change(S.WIFI, wifiState(value.state), previous = wifiState(value.previous))
                BT_STATE -> {
                    tracker.change(S.BLUETOOTH, btState(value.state), previous = btState(value.previous))
                    if (value.state == BluetoothAdapter.STATE_OFF) tracker.bluetoothOff()
                    else if (value.state == BluetoothAdapter.STATE_ON) tracker.bluetoothOn()
                }
                BT_NAME, BT_ALIAS -> value.address?.let { address ->
                    val name = value.name ?: bluetooth?.getRemoteDevice(address)?.let(::deviceName)
                    if (name != null && (deviceNames.size < 256 || address in deviceNames)) deviceNames[address] = name
                }
                BT_CONNECTED, BT_DISCONNECTED -> value.address?.let { address ->
                    val name = value.name ?: deviceNames[address] ?: runCatching { bluetooth?.getRemoteDevice(address)?.let(::deviceName) }.getOrNull()
                    if (name != null && (deviceNames.size < 256 || address in deviceNames)) deviceNames[address] = name
                    tracker.bluetoothConnection(StateEventTracker.Device(address, name), value.action == BT_CONNECTED, value.transport)
                }
                NFC_STATE -> tracker.change(S.NFC, wifiState(value.state))
                AP_STATE -> if (value.apMode == 1) {
                    val enabled = apState(value.state)
                    val iface = value.iface
                    if (enabled != null && iface != null) {
                        if (hotspotInterfaces.size < 16 || iface in hotspotInterfaces) {
                            hotspotInterfaces[iface] = enabled
                            tracker.change(S.HOTSPOT, hotspotInterfaces.values.any { it }, previous = apState(value.previous))
                            if (!enabled) hotspotInterfaces.remove(iface)
                        }
                    }
                }
                DEFAULT_DATA -> {
                    defaultData = if (value.sub >= 0) value.sub else SubscriptionManager.getDefaultDataSubscriptionId()
                    tracker.defaultDataChanged(defaultData)
                }
            }
        }
    }
    private fun method(className: String, name: String, vararg parameters: Class<*>, classLoader: ClassLoader = loader) =
        Class.forName(className, false, classLoader).getDeclaredMethod(name, *parameters).apply { isAccessible = true }
    private fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
    fun install(id: String, handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        val observe: (Method, SystemEventSources.Observer) -> AutoCloseable = { method, observer -> add(method, scope.observer(observer)) }
        when (id) {
            S.WIFI_CONNECTION -> installWifi(handles, observe)
            S.VPN -> installVpn(handles, observe)
            S.MOBILE_DATA -> installData(handles, observe)
            S.DARK -> installDark(handles, observe)
            S.TORCH -> installTorch(handles)
            in directBroadcasts -> installStateBroadcast(id, handles)
            else -> error("未知状态来源：$id")
        }
    }
    private data class WifiCapture(val connected: Boolean?, val info: StateEventTracker.Wifi)
    private fun installWifi(handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "wifi")
        val wifiLoader = requireNotNull(binder?.javaClass?.classLoader) { "Wi-Fi 服务加载器不可用" }
        val type = Class.forName("com.android.server.wifi.ClientModeImpl", false, wifiLoader)
        val state = try { SystemSourceMethods.field(type, "mNetworkAgentState", NetworkInfo.DetailedState::class.java.name) }
            catch (_: NoSuchFieldException) { SystemSourceMethods.field(type, "mNetworkInfo", NetworkInfo::class.java.name) }
        val info = field(type, "mWifiInfo")
        val primary = try { type.getDeclaredMethod("isPrimary").apply {
            check(returnType == Boolean::class.javaPrimitiveType && !java.lang.reflect.Modifier.isStatic(modifiers)) { "Wi-Fi 主连接判定签名不符" }; isAccessible = true
        } } catch (_: NoSuchMethodException) { null }
        val injector = if (primary == null) field(type, "mWifiInjector") else null
        val mainClient = injector?.type?.getDeclaredMethod("getClientModeImpl")?.apply {
            check(returnType == type && !java.lang.reflect.Modifier.isStatic(modifiers)) { "Wi-Fi 主实例契约不符" }; isAccessible = true
        }
        check(WifiInfo::class.java.isAssignableFrom(info.type)) { "Wi-Fi 状态字段类型不符" }
        val discovery = SystemSourceMethods(wifiLoader)
        fun wifiMethod(name: String, parameters: List<String>, result: String = "void") = discovery.service(
            com.hewei.hukori.discovery.SystemMethodQuery("wifi.$name/2", type.name, name, result, listOf(parameters)))
        val oldNetworkInfo = state.type == NetworkInfo::class.java
        val connection = if (oldNetworkInfo) wifiMethod("setNetworkDetailedState", listOf("android.net.NetworkInfo\$DetailedState"), "boolean")
            else wifiMethod("sendNetworkChangeBroadcast", listOf("android.net.NetworkInfo\$DetailedState"))
        val identity = if (oldNetworkInfo) wifiMethod("sendNetworkStateChangeBroadcast", listOf("java.lang.String"))
            else if (type.declaredMethods.any { it.name == "sendNetworkChangeBroadcastWithCurrentState" }) wifiMethod("sendNetworkChangeBroadcastWithCurrentState", emptyList()) else null
        val signal = wifiMethod("sendRssiChangeBroadcast", listOf("int"))
        fun capture(receiver: Any?): WifiCapture? {
            if (if (primary != null) primary.invoke(receiver) != true else mainClient!!.invoke(injector!!.get(receiver)) !== receiver) return null
            val current = if (oldNetworkInfo) (state.get(receiver) as? NetworkInfo)?.detailedState else state.get(receiver) as? NetworkInfo.DetailedState
            val connected = when (current) { NetworkInfo.DetailedState.CONNECTED -> true; NetworkInfo.DetailedState.DISCONNECTED, NetworkInfo.DetailedState.FAILED -> false; else -> null }
            return WifiCapture(connected, wifiSnapshot(info.get(receiver) as WifiInfo))
        }
        handles += add(connection, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? = capture(receiver)
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || ready.intersect(setOf(S.WIFI_CONNECTION, S.WIFI_SIGNAL)).isEmpty()) return
                val previous = state as? WifiCapture ?: return
                val next = capture(receiver) ?: return
                if (next.connected == null || previous.connected == next.connected && (identity != null || next.connected != true)) return
                enqueue { tracker.wifiConnection(next.connected, if (next.connected) next.info else null, previous.connected) }
            }
        })
        if (identity != null) handles += add(identity, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? = capture(receiver)
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || ready.intersect(setOf(S.WIFI_CONNECTION, S.WIFI_SIGNAL)).isEmpty()) return
                val current = state as? WifiCapture ?: return
                if (current.connected != true) return
                enqueue { tracker.wifiConnection(true, current.info) }
            }
        })
        handles += add(signal, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? = capture(receiver)
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || ready.intersect(setOf(S.WIFI_CONNECTION, S.WIFI_SIGNAL)).isEmpty()) return
                val captured = state as? WifiCapture ?: return
                if (captured.connected != true) return
                val rssi = args[0] as Int
                if (rssi !in -126..-1) return
                enqueue { tracker.wifiSignal(captured.info, rssi, level(rssi)) }
            }
        })
    }
    private data class VpnCapture(val user: Int, val connected: Boolean, val packageName: String?)
    private fun installVpn(handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        val target = methods.service(com.hewei.hukori.discovery.SystemMethodQuery("updateState/1", "com.android.server.connectivity.Vpn", "updateState", "void", listOf(listOf("android.net.NetworkInfo\$DetailedState", "java.lang.String"))))
        val info = field(target.declaringClass, "mNetworkInfo")
        val userId = try { SystemSourceMethods.field(target.declaringClass, "mUserId", "int") }
            catch (_: NoSuchFieldException) { SystemSourceMethods.field(target.declaringClass, "mUserHandle", "int") }
        val legacyAgent = userId.name == "mUserHandle"
        val agent = field(target.declaringClass, "mNetworkAgent")
        val preparedPackage = target.declaringClass.getMethod("getPackage").also {
            check(it.returnType == String::class.java) { "VPN 应用身份访问不符" }
        }
        fun packageName(receiver: Any): String? = (preparedPackage.invoke(receiver) as? String)
            ?.takeIf(com.hewei.hukori.model.ApplicationActions::validPackage)
        handles += add(target, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                receiver ?: return null
                return synchronized(receiver) {
                    val id = userId.getInt(receiver)
                    if (id != user()) null else VpnCapture(id,
                        (info.get(receiver) as NetworkInfo).detailedState == NetworkInfo.DetailedState.CONNECTED, packageName(receiver))
                }
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || S.VPN !in ready) return
                val before = state as? VpnCapture ?: return
                if (before.user != user()) return
                receiver ?: return
                val current = synchronized(receiver) {
                    val next = (info.get(receiver) as NetworkInfo).detailedState
                    val connected = when (next) {
                        NetworkInfo.DetailedState.CONNECTED -> if (agent.get(receiver) != null) true else return
                        // Legacy agentDisconnect clears the agent after this committed updateState.
                        NetworkInfo.DetailedState.DISCONNECTED, NetworkInfo.DetailedState.FAILED ->
                            if (legacyAgent || agent.get(receiver) == null) false else return
                        else -> return
                    }
                    VpnCapture(before.user, connected, if (connected) packageName(receiver) else null)
                }
                enqueue { tracker.vpn(before.user, current.connected, before.connected, current.packageName, before.packageName) }
            }
        })
    }
    private data class DataCapture(val slot: Int, val sub: Int, val old: Boolean)
    private fun installData(handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        val target = methods.service(com.hewei.hukori.discovery.SystemMethodQuery("notifyUserMobileDataStateChangedForPhoneId/1", "com.android.server.TelephonyRegistry", "notifyUserMobileDataStateChangedForPhoneId", "void", listOf(listOf("int", "int", "boolean"))))
        val dataState = field(target.declaringClass, "mUserMobileDataState")
        val records = field(target.declaringClass, "mRecords")
        handles += add(target, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? {
                val slot = args[0] as Int; val sub = args[1] as Int
                if (sub < 0) return null
                return synchronized(records.get(receiver)) {
                    val values = dataState.get(receiver) as BooleanArray
                    if (slot !in values.indices) null else DataCapture(slot, sub, values[slot])
                }
            }
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || S.MOBILE_DATA !in ready) return
                val before = state as? DataCapture ?: return
                val next = synchronized(records.get(receiver)) { (dataState.get(receiver) as BooleanArray).getOrNull(before.slot) } ?: return
                if (next == before.old || next != args[2]) return
                enqueue { tracker.data(before.slot, before.sub, next, before.old, defaultData) }
            }
        })
    }
    private fun installDark(handles: MutableList<AutoCloseable>, add: (Method, SystemEventSources.Observer) -> AutoCloseable) {
        val layout = listOf("android.content.res.Configuration", "boolean", "boolean", "int")
        val target = methods.service(com.hewei.hukori.discovery.SystemMethodQuery("updateGlobalConfigurationLocked/2", "com.android.server.wm.ActivityTaskManagerService", "updateGlobalConfigurationLocked", "int", listOf(layout, layout + "boolean")))
        val config = method(target.declaringClass.name, "getGlobalConfiguration")
        handles += add(target, object : SystemEventSources.Observer {
            override fun before(receiver: Any?, args: Array<Any?>): Any? = night((config.invoke(receiver) as Configuration).uiMode)
            override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                if (error != null || S.DARK !in ready) return
                val old = state as? Boolean ?: return
                val next = night((config.invoke(receiver) as Configuration).uiMode) ?: return
                if (old != next) enqueue { tracker.change(S.DARK, next, previous = old) }
            }
        })
    }
    private fun installTorch(handles: MutableList<AutoCloseable>) {
        val manager = requireNotNull(ctx.getSystemService(CameraManager::class.java))
        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        // CameraManager filters callbacks by this context's device. Its first value seeds each camera;
        // subsequent notifications carry the same committed status as CameraManagerGlobal's callback.
        val callback = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                if (active.get()) enqueue { if (active.get()) tracker.torch(cameraId.take(128), enabled) }
            }
            override fun onTorchModeUnavailable(cameraId: String) {
                // An unavailable camera is not evidence that the last illuminated lamp turned off.
            }
        }
        // Register cleanup before the call: registration may fail after retaining the callback.
        // Keep the owner retryable if unregister itself throws.
        var registered = true
        handles += AutoCloseable {
            active.set(false)
            if (registered) { manager.unregisterTorchCallback(callback); registered = false }
        }
        manager.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
    }
    override fun close() {
        synchronized(configurationLock) { scope.invalidate(); ready = emptySet(); selected = emptySet() }
        var cleanupFailure: Throwable? = null
        broadcastOwners.entries.toList().forEach { (id, owner) ->
            try { owner.close(); broadcastOwners.remove(id, owner) }
            catch (error: Throwable) { if (cleanupFailure == null) cleanupFailure = error else cleanupFailure!!.addSuppressed(error) }
        }
        val retired = work; stopping = true
        retired?.close(); check(retired == null || retired.awaitClosed(2000)) { "状态采集线程尚未退出" }
        work = null; stopping = false
        tracker.select(emptySet()); deviceNames.clear(); hotspotInterfaces.clear(); sampleStamp = null
        cleanupFailure?.let { throw it }
    }
}
