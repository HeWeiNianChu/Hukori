package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.invoke.MethodHandle

/** Exact AOSP layouts selected by signature: caller user, explicit user, attribution, device. */
internal class ClipboardMethodContract(private val target: HukoriCallTarget, private val clip: Class<*>,
    private val packageName: String, private val user: Int, private val callerUser: Int) {
    private fun route(name: String, result: Class<*>, vararg prefix: Class<*>): MethodHandle {
        target.optional(name, result, *prefix, String::class.java, String::class.java, Integer.TYPE, Integer.TYPE)?.let { return SystemControlAccess.fixed(it, prefix.size, packageName, null, user, 0) }
        target.optional(name, result, *prefix, String::class.java, String::class.java, Integer.TYPE)?.let { return SystemControlAccess.fixed(it, prefix.size, packageName, null, user) }
        target.optional(name, result, *prefix, String::class.java, Integer.TYPE)?.let { return SystemControlAccess.fixed(it, prefix.size, packageName, user) }
        if(user == callerUser) target.optional(name, result, *prefix, String::class.java)?.let { return SystemControlAccess.fixed(it, prefix.size, packageName) }
        throw CapabilityUnavailable("剪贴板缺少匹配当前用户的 $name 接口")
    }
    // Reading must not require a write method and vice versa.
    val read by lazy { route("getPrimaryClip", clip) }
    val clear by lazy { route("clearPrimaryClip", Void.TYPE) }
    val write by lazy { route("setPrimaryClip", Void.TYPE, clip) }
}
