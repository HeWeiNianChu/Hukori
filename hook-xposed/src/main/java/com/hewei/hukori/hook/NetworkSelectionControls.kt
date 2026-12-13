package com.hewei.hukori.hook

import android.content.*
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.telephony.SubscriptionManager
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal object SavedWifiNetworks {
    fun read(context: Context): List<SavedWifiNetwork> {
        val manager = context.getSystemService(WifiManager::class.java) ?: throw CapabilityUnavailable("设备不支持 WiFi")
        // System-server scoped read; platform permission checks and original failure/cleanup propagation remain.
        @android.annotation.SuppressLint("MissingPermission")
        val networks = manager.configuredNetworks ?: throw CapabilityUnavailable("无法读取已保存的 WiFi")
        if(networks.size > 1024) throw CapabilityUnavailable("已保存 WiFi 超出读取预算")
        return networks.map { config ->
            val ssid = requireNotNull(StateTriggers.ssid(config.SSID ?: throw CapabilityUnavailable("已保存网络名称缺失")))
            if(config.networkId < 0 || ssid.isBlank() || ssid.length > 128) throw CapabilityUnavailable("已保存网络身份不完整")
            SavedWifiNetwork(config.networkId, ssid)
        }.also { list -> if(list.map { it.networkId }.distinct().size != list.size) throw CapabilityUnavailable("已保存网络 ID 不唯一") }
            .sortedWith(compareBy<SavedWifiNetwork> { it.ssid }.thenBy { it.networkId })
    }
}

internal abstract class ObservedSystemControls(protected val context: Context, access: SystemControlAccess,
    protected val dispatch: (() -> Unit) -> Unit, private val emergency: (() -> Unit) -> Unit) : SystemStateBinding(access) {
    private val observations = java.util.concurrent.ConcurrentHashMap.newKeySet<ControlObservation>()
    override val quiescent get() = observations.isEmpty()
    override val valid get() = super.valid && observations.none { !it.active }
    protected fun requireIdle() { require(observations.isEmpty()) { "同一系统资源已有操作正在等待或清理" } }
    protected fun observe(token: RunToken, start: (ControlObservation) -> Unit): ControlPending {
        require(observations.isEmpty()) { "同一系统资源已有操作正在等待或清理" }
        val job = ControlObservation(dispatch, token::check, { observations.remove(it) }, emergency, initiallyReady = false)
        observations.add(job)
        try { token.check(); start(job) } catch(t: Throwable) { job.fail(t) } finally { job.initialized() }
        return job.pending()
    }
    protected fun receiver(job: ControlObservation, actions: List<String>, changed: () -> Unit) {
        val queued = AtomicBoolean()
        val destination = AtomicReference<(() -> Unit)?>(changed)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if(intent?.action !in actions || destination.get() == null || !queued.compareAndSet(false, true)) return
                job.event { queued.set(false); destination.get()?.invoke() }
            }
        }
        // ContextImpl can retain its dispatcher before the registration Binder call fails.
        // Own cleanup before registration; initialization prevents premature retirement.
        var registered = false
        var cleanupAttempted = false
        job.own(AutoCloseable {
            destination.set(null)
            val firstCleanup = !cleanupAttempted
            cleanupAttempted = true
            try { context.unregisterReceiver(receiver) }
            catch (failure: IllegalArgumentException) {
                // After a failed unregister the remote result is unknown; retain the owner.
                if(registered || !firstCleanup || failure.message?.startsWith("Receiver not registered:") != true) throw failure
            }
        })
        PlatformReceiverRegistration.register(context, receiver,
            IntentFilter().also { f -> actions.forEach(f::addAction) }, null, null)
        registered = true
    }
    override fun close() {
        var failure: Throwable? = null
        observations.toList().forEach { try { it.close() } catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) } }
        try { super.close() } catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) }
        failure?.let { throw it }
    }
}

internal class WifiNetworkControls(context: Context, access: SystemControlAccess, dispatch: (() -> Unit) -> Unit,
    emergency: (() -> Unit) -> Unit) : ObservedSystemControls(context, access, dispatch, emergency) {
    private val wifi by lazy { context.getSystemService(WifiManager::class.java) ?: throw CapabilityUnavailable("设备不支持 WiFi") }
    private val network by lazy { context.getSystemService(ConnectivityManager::class.java) ?: throw CapabilityUnavailable("网络服务不可用") }
    private val listenerType by lazy { access.type("android.net.wifi.WifiManager\$ActionListener") }
    private val connect by lazy { HukoriCallTarget(wifi, WifiManager::class.java).required("connect", Void.TYPE, Integer.TYPE, listenerType) }
    private fun connected(target: SavedWifiNetwork): Boolean {
        if(wifi.wifiState != WifiManager.WIFI_STATE_ENABLED) return false
        // System-server scoped read; platform permission checks and original failure/cleanup propagation remain.
        @android.annotation.SuppressLint("MissingPermission")
        val link = network.getNetworkInfo(ConnectivityManager.TYPE_WIFI) ?: throw CapabilityUnavailable("WiFi 连接状态不可读取")
        if(!link.isConnected) return false
        val info = wifi.connectionInfo ?: throw CapabilityUnavailable("WiFi 连接身份不可读取")
        return info.networkId == target.networkId && StateTriggers.ssid(info.ssid) == target.ssid
    }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        token.check()
        requireIdle()
        if(plan.provider == SystemStateCapabilities.DISCONNECT) {
            val manager = wifi
            token.check() // Service preparation may have outlived cancellation or the deadline.
            if(!manager.disconnect()) throw CapabilityUnavailable("系统拒绝断开 WiFi")
            return submitted()
        }
        val target = SavedWifiNetworks.read(context).singleOrNull { it.networkId == plan.int("networkId") && it.ssid == plan.text("ssid") }
            ?: throw CapabilityUnavailable("已保存网络已删除或身份变化，请重新选择")
        val call = connect // Resolve before enabling WiFi or registering resources.
        if(connected(target)) return mapOf("status" to "UNCHANGED", "networkId" to target.networkId, "ssid" to target.ssid)
        return observe(token) { job ->
            val destination = AtomicReference<((String, Int?) -> Unit)?>(null)
            val listener = Proxy.newProxyInstance(listenerType.classLoader, arrayOf(listenerType)) { proxy, method, args ->
                when(method.name) {
                    "onSuccess" -> { destination.get()?.invoke("success", null); null }
                    "onFailure" -> { destination.get()?.invoke("failure", args?.firstOrNull() as? Int); null }
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "toString" -> "HukoriWifiActionListener"
                    else -> null
                }
            }
            job.own(AutoCloseable { destination.set(null) })
            val sequence = WifiConnectionSequence(object : WifiConnectionSequence.Port {
                override fun connected() = connected(target)
                override fun state() = when(wifi.wifiState) {
                    WifiManager.WIFI_STATE_ENABLED -> WifiConnectionSequence.State.ENABLED
                    WifiManager.WIFI_STATE_DISABLED -> WifiConnectionSequence.State.DISABLED
                    WifiManager.WIFI_STATE_ENABLING -> WifiConnectionSequence.State.ENABLING
                    WifiManager.WIFI_STATE_DISABLING -> WifiConnectionSequence.State.DISABLING
                    else -> WifiConnectionSequence.State.UNKNOWN
                }
                override fun stillSaved() = SavedWifiNetworks.read(context).any { it == target }
                override fun enable() = wifi.setWifiEnabled(true)
                override fun connect() { call.invokeWithArguments(target.networkId, listener) }
            }, token::check) {
                job.success(mapOf("status" to "CONNECTED", "networkId" to target.networkId, "ssid" to target.ssid))
            }
            destination.set { event, reason -> job.event {
                if(event == "failure") job.fail(CapabilityUnavailable("连接 WiFi 被拒绝（${reason ?: "未知原因"}）")) else sequence.changed()
            } }
            receiver(job, listOf(WifiManager.WIFI_STATE_CHANGED_ACTION, WifiManager.NETWORK_STATE_CHANGED_ACTION,
                WifiManager.SUPPLICANT_CONNECTION_CHANGE_ACTION), sequence::changed)
            if(job.active) sequence.changed()
        }
    }
}

internal class DefaultDataControls(context: Context, access: SystemControlAccess, dispatch: (() -> Unit) -> Unit,
    emergency: (() -> Unit) -> Unit) : ObservedSystemControls(context, access, dispatch, emergency) {
    private val subscriptions by lazy { context.getSystemService(SubscriptionManager::class.java) ?: throw CapabilityUnavailable("订阅服务不可用") }
    private val sub by lazy { service("isub", "com.android.internal.telephony.ISub") }
    private val set by lazy { HukoriCallTarget(sub.api, sub.type).required("setDefaultDataSubId", Void.TYPE, Integer.TYPE) }
    // System-server scoped read; platform permission checks and original failure/cleanup propagation remain.
    @android.annotation.SuppressLint("MissingPermission")
    private fun active(): List<SystemStateRuntime.Sim> = (subscriptions.activeSubscriptionInfoList ?: throw CapabilityUnavailable("无法读取活动 SIM"))
        .also { if(it.size > 32) throw CapabilityUnavailable("活动订阅列表超出预算") }
        .map { SystemStateRuntime.Sim(it.subscriptionId, it.simSlotIndex) }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        token.check()
        requireIdle()
        val call = set
        val current = SubscriptionManager.getDefaultDataSubscriptionId()
        val selected = SystemStateRuntime.selectSim(active(), current, plan.text("selection"), plan.text("slot").toIntOrNull() ?: 1)
        fun result(status: String) = mapOf("status" to status, "subscriptionId" to selected.id, "slot" to selected.slot + 1)
        if(current == selected.id) return result("UNCHANGED")
        return observe(token) { job ->
            fun refresh() {
                if(selected !in active()) throw CapabilityUnavailable("目标 SIM 已不可用")
                if(SubscriptionManager.getDefaultDataSubscriptionId() == selected.id) job.success(result("CHANGED"))
            }
            receiver(job, listOf("android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED",
                "android.intent.action.ACTION_SUBINFO_RECORD_UPDATED"), ::refresh)
            if(!job.active) return@observe
            if(selected !in active()) throw CapabilityUnavailable("目标 SIM 已变化，未提交切换")
            token.check()
            call.invokeWithArguments(selected.id)
            refresh()
        }
    }
}
