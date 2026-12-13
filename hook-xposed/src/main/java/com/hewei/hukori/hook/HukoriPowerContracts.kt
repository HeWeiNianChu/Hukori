package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.HukoriMethodContracts

/** Select an equivalent route before submitting anything. Each operation prepares independently. */
internal class HukoriPowerMethods(
    private val direct: () -> HukoriCallTarget?,
    private val manager: () -> HukoriCallTarget,
    private val packageName: String,
) {
    val wake by lazy {
        val call = direct()?.optional("wakeUp", Void.TYPE, java.lang.Long.TYPE, Integer.TYPE, String::class.java, String::class.java)
        val bound = if (call != null) SystemControlAccess.fixed(call, 1, 2, "Hukori:automation", packageName)
        else SystemControlAccess.fixed(manager().required("wakeUp", Void.TYPE, java.lang.Long.TYPE, Integer.TYPE, String::class.java), 1, 2, "Hukori:automation")
        ControlCalls(bound, Void.TYPE, java.lang.Long.TYPE)
    }
    val sleep by lazy {
        // Preserve default/adjacent groups on recent systems; display=0 would narrow the operation.
        val call = direct()?.optional("goToSleep", Void.TYPE, java.lang.Long.TYPE, Integer.TYPE, Integer.TYPE)
            ?: manager().optional("goToSleep", Void.TYPE, java.lang.Long.TYPE, Integer.TYPE, Integer.TYPE)
        val bound = if (call != null) SystemControlAccess.fixed(call, 1, 0, 0)
        else manager().required("goToSleep", Void.TYPE, java.lang.Long.TYPE)
        ControlCalls(bound, Void.TYPE, java.lang.Long.TYPE)
    }
}

/** (int,int) changed meaning without changing its descriptor. Check the caller layout as well. */
internal class HukoriDeviceLockMethods(trust: HukoriCallTarget, manager: Class<*>, context: HukoriCallTarget, userId: Int) {
    enum class Profile { USER, ASSOCIATED_DISPLAY, DEVICE }
    val profile: Profile
    private val read: ControlCalls
    private val identity: ControlCalls?
    init {
        val one = trust.optional("isDeviceLocked", java.lang.Boolean.TYPE, Integer.TYPE)
        val two = trust.optional("isDeviceLocked", java.lang.Boolean.TYPE, Integer.TYPE, Integer.TYPE)
        val userCaller = HukoriMethodContracts.optional(manager, "isDeviceLocked", java.lang.Boolean.TYPE, Integer.TYPE)
        val deviceCaller = HukoriMethodContracts.optional(manager, "isDeviceLocked", java.lang.Boolean.TYPE, Integer.TYPE, Integer.TYPE)
        if (one != null && two == null && userCaller != null && deviceCaller == null) {
            profile = Profile.USER
            identity = null
            read = ControlCalls(SystemControlAccess.fixed(one, 0, userId), java.lang.Boolean.TYPE)
        } else if (two != null && one == null && userCaller != null) {
            profile = if (deviceCaller != null) Profile.DEVICE else Profile.ASSOCIATED_DISPLAY
            val name = if (profile == Profile.DEVICE) "getDeviceId" else "getAssociatedDisplayId"
            identity = ControlCalls(context.required(name, Integer.TYPE), Integer.TYPE)
            read = ControlCalls(SystemControlAccess.fixed(two, 0, userId), java.lang.Boolean.TYPE, Integer.TYPE)
        } else throw CapabilityUnavailable("设备锁定接口的用户 / 显示 / 设备参数布局尚未核对")
    }
    // Context device association can change. Read the identity at execution, never cache its value.
    fun locked(): Boolean = identity?.let { read.truth(it.integer()) } ?: read.truth()
}
