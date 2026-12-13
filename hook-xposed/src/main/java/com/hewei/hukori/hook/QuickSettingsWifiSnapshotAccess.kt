package com.hewei.hukori.hook

import android.os.Handler
import android.os.Message
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** One finite initialization of an owned, listener-free Tracker when the borrowed one is stopped.
 * Uses the Android 16 sample's named initialization steps, never an R8 lambda ordinal or onStart.
 * Managers, injector, clock and looper remain borrowed. No thread or listener is started here.
 */
internal class QuickSettingsWifiSnapshotAccess(
    m: SystemBarMembers,
    private val handlerFactory: (Any) -> QuietHandler = { borrowed ->
        val handler = object : Handler((borrowed as Handler).looper) {
            var attempted = false
            override fun sendMessageAtTime(msg: Message, uptimeMillis: Long): Boolean {
                attempted = true
                throw CapabilityUnavailable("Wi-Fi 临时快照意外请求了异步回调")
            }
        }
        QuietHandler(handler) { check(!handler.attempted) { "Wi-Fi 临时快照存在未完成回调" } }
    },
) {
    class QuietHandler(val value: Any, val validate: () -> Unit)
    private val trackerName = "com.android.wifitrackerlib.WifiPickerTracker"
    private val entryName = "com.android.wifitrackerlib.WifiEntry"
    private val trackerType = m.type(trackerName)
    private val injector = m.field(trackerName, "mInjector", "com.android.wifitrackerlib.WifiTrackerInjector")
    private val context = m.field(trackerName, "mContext", "android.content.Context")
    private val wifi = m.field(trackerName, "mWifiManager", "android.net.wifi.WifiManager")
    private val connectivity = m.field(trackerName, "mConnectivityManager", "android.net.ConnectivityManager")
    private val main = m.field(trackerName, "mMainHandler", "android.os.Handler")
    private val updates = m.field(trackerName, "mScanResultUpdater", "com.android.wifitrackerlib.ScanResultUpdater")
    private val clock = m.field(updates.type.name, "mClock")
    private val maximumAge = m.field(updates.type.name, "mMaxScanAgeMillis", "long")
    private val interval = m.field(trackerName, "mScanIntervalMillis", "long")
    private val constructor = trackerType.getDeclaredConstructor(*arrayOf(
        injector.type, m.type("androidx.lifecycle.Lifecycle"), context.type, wifi.type, connectivity.type,
        main.type, main.type, m.type("java.time.Clock"), java.lang.Long.TYPE, java.lang.Long.TYPE,
        m.type("$trackerName\$WifiPickerTrackerCallback"),
    )).apply { isAccessible = true }
    private val configure = m.method(trackerName, "updateWifiConfigurationsInternal", "void")
    private val passpoints = m.method(wifi.type.name, "getPasspointConfigurations", "java.util.List")
    private val updatePasspoints = m.method(trackerName, "updatePasspointConfigurations", "void", "java.util.List")
    private val subscription = m.method("android.telephony.SubscriptionManager", "getDefaultDataSubscriptionId", "int")
    private val updateSubscription = m.method(trackerName, "handleDefaultSubscriptionChanged", "void", "int")
    private val currentNetwork = m.method(wifi.type.name, "getCurrentNetwork", "android.net.Network")
    private val currentInfo = m.method(wifi.type.name, "getConnectionInfo", "android.net.wifi.WifiInfo")
    private val supplicant = m.method(currentInfo.returnType.name, "getSupplicantState", "android.net.wifi.SupplicantState")
    private val completed = m.field(supplicant.returnType.name, "COMPLETED").get(null)
    private val capabilities = m.method(connectivity.type.name, "getNetworkCapabilities", "android.net.NetworkCapabilities", "android.net.Network")
    private val builderType = m.type("android.net.NetworkCapabilities\$Builder")
    private val builder = builderType.getDeclaredConstructor(capabilities.returnType).apply { isAccessible = true }
    private val transport = m.method(builderType.name, "setTransportInfo", builderType.name, "android.net.TransportInfo")
    private val build = m.method(builderType.name, "build", capabilities.returnType.name)
    private val updateNetwork = m.method(trackerName, "handleNetworkCapabilitiesChanged", "void", "android.net.Network", capabilities.returnType.name)
    private val link = m.method(connectivity.type.name, "getLinkProperties", "android.net.LinkProperties", "android.net.Network")
    private val entries = m.method(trackerName, "getAllWifiEntries", "java.util.List")
    private val updateLink = m.method(entryName, "updateLinkProperties", "void", "android.net.Network", link.returnType.name)
    private val updateScans = m.method(trackerName, "conditionallyUpdateScanResults", "void", "boolean", "boolean")
    private val updateEntries = m.method(trackerName, "updateWifiEntries", "void", "int")
    private val defaultCallback = m.field(trackerName, "mDefaultNetworkCallback")
    private val defaultChanged = m.method(defaultCallback.type.name, "onCapabilitiesChanged", "void", "android.net.Network", capabilities.returnType.name)
    private val stableFields = listOf(injector, context, wifi, connectivity, main, updates)

    private fun unavailable(): Nothing = throw CapabilityUnavailable("Wi-Fi 临时快照来源未就绪或读取期间已变化")
    private fun checkCancellation() { if (Thread.currentThread().isInterrupted) throw InterruptedException("Wi-Fi 临时快照已取消") }

    inner class Read internal constructor(private val original: Any, private val values: List<Any>,
        private val sourceClock: Any, private val age: Long, private val scanInterval: Long) {
        fun validate() {
            if (stableFields.indices.any { stableFields[it].get(original) !== values[it] } ||
                clock.get(values[5]) !== sourceClock || maximumAge.getLong(values[5]) != age || interval.getLong(original) != scanInterval) unavailable()
        }
        fun <T> evaluate(defaultNetwork: () -> Any?, map: (Any) -> T): T {
            validate(); checkCancellation()
            val handler = handlerFactory(values[4])
            // A null Lifecycle does not enqueue lifecycle attachment; a null callback has no UI
            // notifications. Any unexpected ordinary post fails before reaching the borrowed queue.
            val owned = construct { constructor.newInstance(values[0], null, values[1], values[2], values[3],
                handler.value, handler.value, sourceClock, age, scanInterval, null) }
            handler.validate()
            val manager = values[2]; val connection = values[3]
            val network = currentNetwork.call(manager)
            val default = defaultNetwork()
            fun step(block: () -> Unit) { checkCancellation(); block(); handler.validate(); validate() }
            step { configure.call(owned) }
            step {
                val configurations = passpoints.call(manager) as? List<*> ?: unavailable()
                if (configurations.size > 4096) unavailable()
                updatePasspoints.call(owned, configurations)
            }
            step { updateSubscription.call(owned, subscription.call(null)) }
            val info = currentInfo.call(manager)
            if (network != null && info != null && supplicant.call(info) == completed) {
                step {
                    val caps = capabilities.call(connection, network) ?: unavailable()
                    val copy = construct { builder.newInstance(caps) }
                    transport.call(copy, info)
                    updateNetwork.call(owned, network, build.call(copy))
                }
                step {
                    val properties = link.call(connection, network)
                    if (properties != null) {
                        val all = entries.call(owned) as? List<*> ?: unavailable()
                        if (all.size > 4096) unavailable()
                        all.forEach { updateLink.call(requireNotNull(it), network, properties) }
                    }
                }
            }
            // This reads the existing scan cache once; it does not request a scan or start Scanner.
            step { updateScans.call(owned, true, true) }
            if (default != null) step {
                val caps = capabilities.call(connection, default) ?: unavailable()
                defaultChanged.call(defaultCallback.get(owned) ?: unavailable(), default, caps)
            }
            step { updateEntries.call(owned, 0) }
            if (currentNetwork.call(manager) != network || defaultNetwork() != default) unavailable()
            val answer = map(owned)
            handler.validate(); validate(); checkCancellation()
            if (currentNetwork.call(manager) != network || defaultNetwork() != default) unavailable()
            return answer
        }
    }
    /** Main-thread capture only. Constructor, platform reads and original mapping run in evaluate. */
    fun capture(original: Any): Read {
        if (original.javaClass !== trackerType) unavailable()
        val values = stableFields.map { it.get(original) ?: unavailable() }
        val sourceClock = clock.get(values[5]) ?: unavailable()
        val age = maximumAge.getLong(values[5]); val scanInterval = interval.getLong(original)
        if (age <= 0 || scanInterval <= 0) unavailable()
        return Read(original, values, sourceClock, age, scanInterval).also { it.validate() }
    }
}

private fun <T> construct(block: () -> T): T = try { block() }
catch (failure: InvocationTargetException) { throw failure.targetException }
private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (failure: InvocationTargetException) { throw failure.targetException }
