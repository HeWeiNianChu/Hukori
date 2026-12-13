@file:Suppress("DEPRECATION", "MissingPermission")
package com.hewei.hukori.hook

import android.app.AlarmManager
import android.content.Context
import android.os.*
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.runtime.*
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/** One global owner, independent of the rule/prepared script that enabled it. */
internal class SystemKeepAwake(context: Context, access: SystemControlAccess, methods: SystemSourceMethods,
    install: (Method, String, XposedInterface.Hooker) -> AutoCloseable, enqueue: (() -> Unit) -> Unit) : HukoriKeepAwakeSession {
    private val platform = AndroidAwakePlatform(context, access, methods, install, enqueue)
    private val controller = KeepAwakeController(platform, SystemClock::elapsedRealtime, enqueue)
    override fun snapshot() = controller.snapshot()
    override val idle get() = controller.idle
    override fun configure(plan: SystemControlPlan, token: RunToken) = controller.configure(plan, token)
    override fun close() {
        controller.close()
        // Failed source unhook retains the power binding it may still use.
        platform.close()
    }
}
private class AndroidAwakePlatform(private val context: Context, access: SystemControlAccess, private val methods: SystemSourceMethods,
    private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable, private val enqueue: (() -> Unit) -> Unit) : KeepAwakePlatform, AutoCloseable {
    private val power by lazy { context.getSystemService(PowerManager::class.java) ?: throw CapabilityUnavailable("电源服务不可用") }
    private val alarms by lazy { context.getSystemService(AlarmManager::class.java) ?: throw CapabilityUnavailable("截止通知服务不可用") }
    private val main by lazy { Handler(Looper.getMainLooper()) }
    private val mainPower = lazy { MainDisplayPower(context, access, power) }
    private var source: HukoriInteractiveSource? = null
    override fun interactive() = source?.snapshot()
    private fun owned(handle: AutoCloseable, create: () -> Unit): AutoCloseable {
        try { create(); return handle } catch (t: Throwable) {
            try { handle.close() } catch (cleanup: Throwable) { t.addSuppressed(cleanup); throw ControlBindingFailure(handle, t) }
            throw if (t is ControlBindingFailure) t.cause ?: t else t
        }
    }
    override fun subscribe(event: (Boolean?) -> Unit): AutoCloseable {
        check(source == null) { "常亮来源尚未退出" }
        val selected = HukoriInteractiveSource(HukoriAndroidInteractivePort(mainPower.value, methods), install, enqueue, event)
        source = selected
        val release = AutoCloseable { selected.close(); if (source === selected) source = null }
        return owned(release) { selected.start() }
    }
    override fun acquire(): AutoCloseable {
        val lock = mainPower.value.newWakeLock().apply { setReferenceCounted(false) }
        return owned(AutoCloseable { if (lock.isHeld) lock.release() }) { lock.acquire() }
    }
    override fun deadline(at: Long, event: () -> Unit): AutoCloseable {
        val listener = AlarmManager.OnAlarmListener { event() }
        return owned(AutoCloseable { alarms.cancel(listener) }) {
            alarms.setExact(AlarmManager.ELAPSED_REALTIME, at, "Hukori:keep-awake", listener, main)
        }
    }
    override fun close() { check(source == null); if (mainPower.isInitialized()) mainPower.value.close() }
}
