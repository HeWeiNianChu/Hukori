package com.hewei.hukori.model

/** Native SMS routing is deliberately narrower than a generic peer's user/management scope. */
object PhoneNativeEvents {
    val hosts = setOf("com.android.phone", "com.xiaomi.phone")
    fun isHost(process: String) = process in hosts
    fun accepts(uid: Int, process: String, packages: Set<String>) = uid % 100000 == 1001 && process in hosts && process in packages
}
