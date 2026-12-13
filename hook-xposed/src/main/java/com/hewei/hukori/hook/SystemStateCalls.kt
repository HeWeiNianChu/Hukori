package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.invoke.MethodHandle

/** Only contract absence selects an alternative, before any write. A rejected write never retries. */
internal class AppearanceCall(private val target: HukoriCallTarget, private val user: Int = 0) {
    private val activate = target.optional("setNightModeActivated", java.lang.Boolean.TYPE, java.lang.Boolean.TYPE)
    private val mode by lazy { target.required("getNightMode", Integer.TYPE) }
    private val legacy by lazy { target.required("setNightMode", Void.TYPE, Integer.TYPE) }
    fun set(dark: Boolean, check: () -> Unit) {
        if(activate != null) {
            check()
            if(activate.invokeWithArguments(dark) != true) throw CapabilityUnavailable("系统拒绝更改深色模式")
        } else {
            // Android10 has no override for its twilight schedule. Never replace AUTO with YES/NO.
            val read = mode; val write = legacy
            if(user != 0) throw CapabilityUnavailable("旧版明暗设置接口无法确认当前用户的写入归属")
            val current = read.invokeWithArguments() as Int
            if(current !in 1..2) throw CapabilityUnavailable("系统缺少保留自动计划的深色模式覆盖接口")
            val desired = if(dark) 2 else 1
            check() // The mode read may have outlived cancellation or the deadline.
            write.invokeWithArguments(desired)
            if(read.invokeWithArguments() != desired) throw CapabilityUnavailable("系统未接受明暗模式设置；结果未知")
        }
    }
}
internal class RotationCalls(private val target: HukoriCallTarget) {
    private val int = Integer.TYPE
    private val freeze: MethodHandle by lazy {
        target.optional("freezeDisplayRotation", Void.TYPE, int, int, String::class.java)?.let { SystemControlAccess.fixed(SystemControlAccess.fixed(it, 2, "Hukori"), 0, 0) }
            ?: target.optional("freezeDisplayRotation", Void.TYPE, int, int)?.let { SystemControlAccess.fixed(it, 0, 0) }
            ?: target.optional("freezeRotation", Void.TYPE, int, String::class.java)?.let { SystemControlAccess.fixed(it, 1, "Hukori") }
            ?: target.required("freezeRotation", Void.TYPE, int)
    }
    private val thaw: MethodHandle by lazy {
        target.optional("thawDisplayRotation", Void.TYPE, int, String::class.java)?.let { SystemControlAccess.fixed(it, 0, 0, "Hukori") }
            ?: target.optional("thawDisplayRotation", Void.TYPE, int)?.let { SystemControlAccess.fixed(it, 0, 0) }
            ?: target.optional("thawRotation", Void.TYPE, String::class.java)?.let { SystemControlAccess.fixed(it, 0, "Hukori") }
            ?: target.required("thawRotation", Void.TYPE)
    }
    private val frozen by lazy { target.optional("isDisplayRotationFrozen", java.lang.Boolean.TYPE, int)?.let { SystemControlAccess.fixed(it, 0, 0) }
        ?: target.required("isRotationFrozen", java.lang.Boolean.TYPE) }
    fun set(mode: String, check: () -> Unit) {
        val auto = mode == "AUTO" || mode == "TOGGLE" && frozen.invokeWithArguments() == true
        val call = if(auto) thaw else freeze
        val rotation = if(mode == "LOCK_CURRENT" || mode == "TOGGLE") -1 else if(auto) 0 else mode.toInt() / 90
        check()
        if(auto) call.invokeWithArguments() else call.invokeWithArguments(rotation)
    }
}
internal class RecentsCall(type: Class<*>) {
    private val show = ApplicationMembers.method(type, "showRecentApps", Void.TYPE, java.lang.Boolean.TYPE)
    fun show(host: Any) { ApplicationMembers.call(show, host, false) }
}
internal class PluggedStateReader(private val owner: Any, healthName: String) {
    private val health = StateConditionMembers.field(owner.javaClass, healthName)
    private val lock = requireNotNull(StateConditionMembers.field(owner.javaClass, "mLock", Any::class.java).get(owner))
    private val sources = listOf("chargerAcOnline", "chargerUsbOnline", "chargerWirelessOnline").map { StateConditionMembers.field(health.type, it, java.lang.Boolean.TYPE) } +
        listOfNotNull(StateConditionMembers.optionalField(health.type, "chargerDockOnline", java.lang.Boolean.TYPE))
    fun read(): Boolean = synchronized(lock) {
        val data = health.get(owner) ?: throw CapabilityUnavailable("电池数据尚未就绪")
        sources.any { it.getBoolean(data) }
    }
}
