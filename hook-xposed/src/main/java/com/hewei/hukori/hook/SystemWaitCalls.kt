package com.hewei.hukori.hook

import android.content.Context
import android.os.Binder
import android.os.IInterface
import android.telephony.SubscriptionManager
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean

/** A local Binder listener captures committed registry state under mRecords. No Binder read or
 * user predicate is deferred until after a second call-state transition. */
internal class SystemWaitCalls(private val context: Context, private val loader: ClassLoader, private val user: Int,
    private val enqueue: (() -> Unit) -> Unit, private val publish: (Result<Boolean>) -> Unit) : AutoCloseable {
    private val registryType = loader.loadClass("com.android.server.TelephonyRegistry")
    private val registry = loader.loadClass("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, "telephony.registry").also {
        require(registryType.isInstance(it)) { "电话注册表不是本地服务" }
    }
    private val reader = PhoneCallStateReader(requireNotNull(registry), loader.loadClass("android.telephony.PreciseCallState"))
    private val phoneType = loader.loadClass("com.android.internal.telephony.IPhoneStateListener")
    private val subscriptionType = loader.loadClass("com.android.internal.telephony.IOnSubscriptionsChangedListener")
    private val bool = Boolean::class.javaPrimitiveType!!
    private val int = Int::class.javaPrimitiveType!!
    private val string = String::class.java
    private fun optional(name: String, vararg args: Class<*>): Method? = try {
        registryType.getMethod(name, *args).also { check(it.returnType == Void.TYPE); it.isAccessible = true }
    } catch (_: NoSuchMethodException) { null }
    private val modern = optional("listenWithEventList", bool, bool, int, string, string, phoneType, IntArray::class.java, bool)
    private val feature = if (modern == null) optional("listenForSubscriber", int, string, string, phoneType, int, bool) else null
    private val legacy = if (modern == null && feature == null) requireNotNull(optional("listenForSubscriber", int, string, phoneType, int, bool)) { "电话监听签名尚未适配" } else null
    private val addFeature = optional("addOnSubscriptionsChangedListener", string, string, subscriptionType)
    private val add = addFeature ?: requireNotNull(optional("addOnSubscriptionsChangedListener", string, subscriptionType))
    private val remove = requireNotNull(optional("removeOnSubscriptionsChangedListener", string, subscriptionType))
    private val defaultSubscription = SubscriptionManager::class.java.getField("DEFAULT_SUBSCRIPTION_ID").getInt(null)
    private val events: IntArray = if (modern != null) loader.loadClass("android.telephony.TelephonyCallback").let {
        intArrayOf(it.getDeclaredField("EVENT_PRECISE_CALL_STATE_CHANGED").apply { isAccessible = true }.getInt(null), it.getDeclaredField("EVENT_CALL_STATE_CHANGED").apply { isAccessible = true }.getInt(null))
    } else intArrayOf(loader.loadClass("android.telephony.PhoneStateListener").let {
        it.getField("LISTEN_PRECISE_CALL_STATE").getInt(null) or it.getField("LISTEN_CALL_STATE").getInt(null)
    })
    private val gate = Any()
    private val pending = AtomicBoolean()
    private val live = AtomicBoolean(true)
    private val listeners = LinkedHashMap<Int, Any>()
    private var subscriptionRegistered = false
    private val subscription = localListener(subscriptionType) { name, _ ->
        if (name == "onSubscriptionsChanged" && live.get()) {
            capture()
            if (pending.compareAndSet(false, true)) try { enqueue {
                try { if (live.get()) refresh() } catch (t: Throwable) { publish(Result.failure(t)) } finally { pending.set(false) }
            } } catch (t: Throwable) { pending.set(false); publish(Result.failure(t)) }
        }
    }
    private fun capture() { if (live.get()) publish(runCatching(reader::read)) }
    fun start() {
        try {
            subscriptionRegistered = true
            val identity = Binder.clearCallingIdentity()
            try { if (addFeature != null) add.invoke(registry, context.hukoriOpPackageName, null, subscription) else add.invoke(registry, context.hukoriOpPackageName, subscription) }
            finally { Binder.restoreCallingIdentity(identity) }
            refresh()
            capture()
        } catch (t: Throwable) { try { close() } catch (cleanup: Throwable) { t.addSuppressed(cleanup) }; throw t }
    }
    private fun refresh() {
        // System-server scoped read; platform permission checks and original failure/cleanup propagation remain.
        @android.annotation.SuppressLint("MissingPermission")
        val subs = context.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty().map { it.subscriptionId }.toSet() + defaultSubscription
        require(subs.size <= 33) { "SIM 监听超过预算" }
        synchronized(gate) {
            if (!live.get()) return
            // New records are registered before obsolete ones retire. notifyNow is an actual
            // registry snapshot, and local callback objects never escape to another process.
            (subs - listeners.keys).forEach { id ->
                val callback = localListener(phoneType) { name, _ ->
                    when (name) { "onPreciseCallStateChanged", "onCallStateChanged", "onLegacyCallStateChanged" -> capture() }
                }
                listeners[id] = callback
                listen(id, callback, true)
            }
            (listeners.keys - subs).toList().forEach { id -> listen(id, listeners.getValue(id), false); listeners.remove(id) }
        }
    }
    private fun listen(id: Int, callback: Any, enable: Boolean) {
        val identity = Binder.clearCallingIdentity()
        try {
            when {
                modern != null -> modern.invoke(registry, false, false, id, context.hukoriOpPackageName, null, callback, if (enable) events else intArrayOf(), enable)
                feature != null -> feature.invoke(registry, id, context.hukoriOpPackageName, null, callback, if (enable) events[0] else 0, enable)
                else -> legacy!!.invoke(registry, id, context.hukoriOpPackageName, callback, if (enable) events[0] else 0, enable)
            }
        } finally { Binder.restoreCallingIdentity(identity) }
    }
    override fun close() {
        live.set(false)
        var failure: Throwable? = null
        fun attempt(block: () -> Unit) { try { block() } catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) } }
        synchronized(gate) {
            listeners.toMap().forEach { (id, callback) -> attempt { listen(id, callback, false); listeners.remove(id) } }
            if (subscriptionRegistered) attempt { remove.invoke(registry, context.hukoriOpPackageName, subscription); subscriptionRegistered = false }
        }
        failure?.let { throw it }
    }
}

/** Reflection is confined to preparation; local proxy callbacks carry only bounded facts. */
internal fun localListener(type: Class<*>, callback: (String, Array<out Any?>) -> Unit): Any {
    require(type.isInterface && IInterface::class.java.isAssignableFrom(type))
    val binder = Binder()
    val proxy = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { self, method, args ->
        when (method.name) {
            "asBinder" -> binder
            "equals" -> self === args?.firstOrNull()
            "hashCode" -> System.identityHashCode(self)
            "toString" -> "Hukori local ${type.simpleName}"
            else -> { runCatching { callback(method.name, args ?: emptyArray()) }; null }
        }
    }
    binder.attachInterface(proxy as IInterface, type.name)
    return proxy
}
