package com.hewei.hukori.hook

import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.time.Duration

/** No SDK switch: both queries and the complete result-receiver family must agree. */
internal object HukoriBluetoothContracts {
    data class Route(val paired: Method, val connected: Method, val attribution: Boolean,
        val receiver: Method? = null, val await: Method? = null, val value: Method? = null)
    fun select(api: Class<*>, device: Class<*>, type: (String) -> Class<*>): Route {
        fun method(owner: Class<*>, name: String, result: Class<*>, vararg args: Class<*>): Method {
            val found = owner.getMethod(name, *args)
            if(found.returnType != result || Modifier.isStatic(found.modifiers) != (owner != api && name == "get"))
                throw NoSuchMethodException("${owner.name}#$name contract")
            return found.apply { isAccessible = true }
        }
        val source = try { type("android.content.AttributionSource") } catch(_: ClassNotFoundException) { null }
        val array = java.lang.reflect.Array.newInstance(device, 0).javaClass
        if(source != null) {
            for(result in listOf(java.util.List::class.java, array)) for(name in listOf("getConnectionState", "getConnectionStateWithAttribution")) {
                try { return Route(method(api, "getBondedDevices", result, source), method(api, name, Integer.TYPE, device, source), true) }
                catch(_: NoSuchMethodException) { /* A complete different family may apply. */ }
            }
            for(receiverName in listOf("com.android.bluetooth.x.com.android.modules.utils.SynchronousResultReceiver", "com.android.modules.utils.SynchronousResultReceiver")) {
                val receiver = try { type(receiverName) } catch(_: ClassNotFoundException) { continue }
                val result = try { type("$receiverName\$Result") } catch(_: ClassNotFoundException) { continue }
                for(name in listOf("getConnectionStateWithAttribution", "getConnectionState")) try {
                    val get = method(receiver, "get", receiver)
                    if(!Modifier.isStatic(get.modifiers)) continue
                    return Route(method(api, "getBondedDevices", Void.TYPE, source, receiver), method(api, name, Void.TYPE, device, source, receiver), true,
                        get, method(receiver, "awaitResultNoInterrupt", result, Duration::class.java), method(result, "getValue", Any::class.java, Any::class.java))
                } catch(_: NoSuchMethodException) { /* Continue only before any query has been submitted. */ }
            }
        }
        return Route(method(api, "getBondedDevices", array), method(api, "getConnectionState", Integer.TYPE, device), false)
    }
}
