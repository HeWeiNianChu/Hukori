@file:Suppress("DEPRECATION", "MissingPermission")
package com.hewei.hukori.hook

import android.app.KeyguardManager
import android.content.Context
import android.os.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*

internal class PowerControls(private val context: Context, private val access: SystemControlAccess) : SystemControlBinding {
    private val service = lazy { access.optionalService("power", "android.os.IPowerManager") }
    private val manager by lazy { context.getSystemService(PowerManager::class.java) ?: throw CapabilityUnavailable("电源服务不可用") }
    private val methods = HukoriPowerMethods({ service.value?.let { HukoriCallTarget(it.api, it.type) } },
        { HukoriCallTarget(manager, PowerManager::class.java) }, context.hukoriOpPackageName)
    private val mainPower = lazy { MainDisplayPower(context, access, manager) }
    override val valid get() = (!service.isInitialized() || service.value?.valid != false) &&
        (!mainPower.isInitialized() || mainPower.value.valid)
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        token.check()
        val call = when (plan.provider) {
            SystemControls.WAKE -> methods.wake
            SystemControls.SLEEP -> methods.sleep
            else -> error("未知电源动作")
        }
        token.check(); call.time(SystemClock.uptimeMillis())
        return mapOf("status" to "SUBMITTED")
    }
    override fun read(plan: SystemControlPlan, token: RunToken): Any {
        token.check(); check(plan.provider == SystemControls.SCREEN_MATCH)
        val main = mainPower.value
        token.check(); return main.interactive()
    }
    override fun matches(plan: SystemControlPlan, value: Any) = plan.state(value as Boolean)
    override fun sampleKey(plan: SystemControlPlan) = plan.provider
    override fun close() = SourceResources.closeAll(
        AutoCloseable { if (mainPower.isInitialized()) mainPower.value.close() },
        AutoCloseable { if (service.isInitialized()) service.value?.close() },
    )
}

/** Window/keyguard and trust bindings do not prepare power or each other's operations. */
internal class LockControls(private val context: Context, private val access: SystemControlAccess, private val user: Int) : SystemControlBinding {
    private val window = lazy { access.service("window", "android.view.IWindowManager") }
    private val trust = lazy { access.service("trust", "android.app.trust.ITrustManager") }
    private fun windowTarget() = window.value.let { HukoriCallTarget(it.api, it.type) }
    private val lock by lazy {
        ControlCalls(SystemControlAccess.fixed(windowTarget().required("lockNow", Void.TYPE, Bundle::class.java), 0, null), Void.TYPE)
    }
    private val keyguard by lazy { ControlCalls(windowTarget().required("isKeyguardLocked", java.lang.Boolean.TYPE), java.lang.Boolean.TYPE) }
    private val device by lazy {
        HukoriDeviceLockMethods(trust.value.let { HukoriCallTarget(it.api, it.type) }, KeyguardManager::class.java,
            HukoriCallTarget(context, Context::class.java), user)
    }
    override val valid get() = (!window.isInitialized() || window.value.valid) && (!trust.isInitialized() || trust.value.valid)
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        token.check(); check(plan.provider == SystemControls.LOCK)
        val call = lock
        token.check(); call.nothing()
        return mapOf("status" to "SUBMITTED")
    }
    override fun read(plan: SystemControlPlan, token: RunToken): Any {
        token.check(); check(plan.provider == SystemControls.LOCK_MATCH)
        return if (plan.text("lockKind") == "DEVICE") {
            val call = device; token.check(); call.locked()
        } else { val call = keyguard; token.check(); call.truth() }
    }
    override fun matches(plan: SystemControlPlan, value: Any) = plan.state(value as Boolean)
    override fun sampleKey(plan: SystemControlPlan) = plan.text("lockKind")
    override fun close() = SourceResources.closeAll(
        AutoCloseable { if (window.isInitialized()) window.value.close() },
        AutoCloseable { if (trust.isInitialized()) trust.value.close() },
    )
}
