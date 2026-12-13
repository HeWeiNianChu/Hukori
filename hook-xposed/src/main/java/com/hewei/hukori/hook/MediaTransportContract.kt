package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.invoke.MethodHandle

/** AOSP 8, 10 and current layouts. Select before submitting; never retry an uncertain call. */
internal object MediaTransportContract {
    /** Android 17 adds an optional package filter; null preserves the full authorized session set. */
    fun sessions(target: HukoriCallTarget, componentType: Class<*>): MethodHandle {
        target.optional("getSessions", List::class.java, componentType, Integer.TYPE, String::class.java)?.let {
            return SystemControlAccess.fixed(it, 2, null)
        }
        return target.required("getSessions", List::class.java, componentType, Integer.TYPE)
    }

    fun prepare(target: HukoriCallTarget, name: String, packageName: String,
        callbackType: Class<*>, callback: () -> Any): MethodHandle {
        target.optional(name, Void.TYPE, String::class.java)?.let { return SystemControlAccess.fixed(it, 0, packageName) }
        target.optional(name, Void.TYPE, String::class.java, callbackType)?.let { return SystemControlAccess.fixed(it, 0, packageName, callback()) }
        return target.optional(name, Void.TYPE) ?: throw CapabilityUnavailable("媒体会话缺少已核对的 $name 接口")
    }
}
