package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** Waits for the original eager repository's startup, never starts a second tracker or producer.
 * Lifecycle notifications cover an unchanged initial WifiPickerTrackerInfo (StateFlow conflates it).
 * All source checks run on the existing main dispatcher; only the caller's worker waits.
 */
internal class QuickSettingsWifiTrackerStartup(
    m: SystemBarMembers,
    private val calls: QuickSettingsForeignCalls,
    private val mainDispatcher: Any,
) {
    private val repositoryName = "com.android.systemui.statusbar.pipeline.wifi.data.repository.prod.WifiRepositoryImpl"
    private val repositoryType = m.type(repositoryName)
    private val tracker = m.field(repositoryName, "wifiPickerTracker", "com.android.wifitrackerlib.WifiPickerTracker")
    private val lifecycle = m.field(repositoryName, "lifecycle")
    private val info = m.field(repositoryName, "wifiPickerTrackerInfo")
    private val factory = m.field(repositoryName, "wifiPickerTrackerFactory")
    private val manager = m.field(repositoryName, "wifiManager", "android.net.wifi.WifiManager")
    private val stateFlow = m.type("kotlinx.coroutines.flow.StateFlow")
    private val registry = m.type("androidx.lifecycle.LifecycleRegistry")
    private val statesField = m.optionalField(registry.name, "_currentStateFlow")
    private val states = if (statesField == null) m.method(registry.name, "getCurrentStateFlow", stateFlow.name) else null
    private val function = m.type("kotlin.jvm.functions.Function2")
    private val first = m.method("kotlinx.coroutines.flow.FlowKt", "first", "java.lang.Object",
        "kotlinx.coroutines.flow.Flow", function.name, "kotlin.coroutines.Continuation")
    private val merge = m.optional("kotlinx.coroutines.flow.FlowKt", "merge", "kotlinx.coroutines.flow.Flow", "java.lang.Iterable")
        ?: m.method("kotlinx.coroutines.flow.FlowKt", "merge", "kotlinx.coroutines.flow.internal.ChannelLimitedFlowMerge", "java.lang.Iterable")
    private val fields = listOf(lifecycle, info, factory, manager)
    private fun unavailable(): Nothing = throw CapabilityUnavailable("Wi-Fi 原始初始化来源未就绪或已变化")
    private fun currentStates(owner: Any): Any? = if (statesField != null) statesField.get(owner) else states!!.call(owner)

    inner class Pending internal constructor(private val repository: Any, private val values: List<Any>,
        private val lifecycleStates: Any, private val checkOwner: () -> Unit) {
        private fun validate() {
            checkOwner()
            if (fields.indices.any { fields[it].get(repository) !== values[it] } ||
                currentStates(values[0]) !== lifecycleStates) unavailable()
        }
        /** Creates an owned subscriber. Caller cancels it on timeout; real exit retains its lease. */
        fun start(): QuickSettingsForeignCalls.Call = calls.submit(mainDispatcher) { continuation ->
            validate()
            val predicate = Proxy.newProxyInstance(function.classLoader, arrayOf(function)) { proxy, method, args ->
                when (method.name) {
                    "invoke" -> {
                        validate()
                        val value = tracker.get(repository)
                        if (value != null && !tracker.type.isInstance(value)) unavailable()
                        value != null
                    }
                    "equals" -> proxy === args?.get(0)
                    "hashCode" -> System.identityHashCode(proxy)
                    "toString" -> "HukoriWifiTrackerStartup"
                    else -> error("Unexpected Wi-Fi startup predicate: ${method.name}")
                }
            }
            val events = merge.call(null, listOf(values[1], lifecycleStates)) ?: unavailable()
            first.call(null, events, predicate, continuation)
        }
        fun await(timeoutMs: Long = 2000) {
            val call = start()
            try { call.result.get(timeoutMs, TimeUnit.MILLISECONDS) }
            catch (failure: ExecutionException) { throw failure.cause ?: failure }
            catch (failure: InterruptedException) { Thread.currentThread().interrupt(); throw failure }
            finally { call.cancel() }
        }
        /** Call on main after await, before reading the original tracker. */
        fun validateReady() {
            validate()
            if (!tracker.type.isInstance(tracker.get(repository))) unavailable()
        }
    }
    /** Called on main. The normal ready path does not subscribe or allocate a foreign call. */
    fun capture(repository: Any, validate: () -> Unit): Pending? {
        validate()
        if (!repositoryType.isInstance(repository)) unavailable()
        tracker.get(repository)?.let { if (!tracker.type.isInstance(it)) unavailable(); return null }
        val values = fields.map { it.get(repository) ?: unavailable() }
        if (!registry.isInstance(values[0]) || !stateFlow.isInstance(values[1])) unavailable()
        val events = currentStates(values[0]) ?: unavailable()
        if (!stateFlow.isInstance(events)) unavailable()
        return Pending(repository, values, events, validate)
    }
}
private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (failure: InvocationTargetException) { throw failure.targetException }
