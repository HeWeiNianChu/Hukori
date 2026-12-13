package com.hewei.hukori.hook

import android.os.IBinder
import android.os.IInterface
import android.os.RemoteCallbackList
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.HukoriSensorNative
import java.lang.reflect.Field

/** Borrows the existing native UID observer. It never registers/unregisters an observer. */
internal class SystemSensorUidPolicy private constructor(private var handle: Long, val writable: Boolean) : AutoCloseable {
    fun active(uid: Int): Boolean { check(handle != 0L); return HukoriSensorNative.active(handle, uid) }
    fun override(uid: Int, active: Boolean?) { check(handle != 0L); HukoriSensorNative.update(handle, uid, when (active) { null -> 0; true -> 1; false -> 2 }) }
    override fun close() { if (handle != 0L) { HukoriSensorNative.destroy(handle); handle = 0 } }
    companion object {
        private fun field(type: Class<*>, name: String): Field? {
            var c: Class<*>? = type
            while (c != null) { try { return c.getDeclaredField(name).apply { isAccessible = true } } catch (_: NoSuchFieldException) { c = c.superclass } }
            return null
        }
        fun prepare(loader: ClassLoader): SystemSensorUidPolicy {
            val access = SystemControlAccess(loader)
            val activity = access.service("activity", "android.app.IActivityManager")
            val observers: Array<Any>
            try {
                val owner = field(activity.api.javaClass, "mUidObserverController")?.get(activity.api) ?: activity.api
                val registry = field(owner.javaClass, "mUidObservers")?.get(owner) as? RemoteCallbackList<*>
                    ?: throw CapabilityUnavailable("未找到系统 UID observer 注册表")
                // Lock the actual RemoteCallbackList container, including binder-death removal.
                // beginBroadcast would interfere with AMS's own broadcast and must not be used.
                val locks = listOf("mInterfaces", "mCallbacks").mapNotNull { field(registry.javaClass, it)?.get(registry) }
                if (locks.size != 1) throw CapabilityUnavailable("UID observer 注册表锁布局不唯一")
                observers = synchronized(locks.single()) {
                    val count = registry.registeredCallbackCount
                    if (count !in 1..256) throw CapabilityUnavailable("UID observer 注册表未就绪或超出预算")
                    Array(count) { index ->
                        val callback = registry.getRegisteredCallbackItem(index) as? IInterface
                            ?: throw CapabilityUnavailable("UID observer 类型不符")
                        callback.asBinder() as Any
                    }
                }
            } finally { activity.close() }
            require(observers.all { it is IBinder })
            val prepared = HukoriSensorNative.prepare(observers)
            return SystemSensorUidPolicy(prepared.handle, prepared.writable)
        }
    }
}
