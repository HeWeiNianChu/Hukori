package com.hewei.hukori.hook

import android.os.Handler
import android.os.Looper
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** Reads the phone process's committed data selection, never a wrapper's default false.
 * Callers own authentication/user checks. This does not describe carrier-merged Wi-Fi.
 */
internal class QuickSettingsMobileDataAccess(
    m: SystemBarMembers,
    private val switcher: () -> Any?,
    private val phones: () -> Array<*>?,
    private val retain: () -> AutoCloseable,
    private val capacity: Int = 16,
    private val queue: (Any) -> SystemBarTasks = { target ->
        val handler = target as Handler
        check(Looper.myLooper() !== handler.looper) { "不能在电话线程等待自身" }
        SystemBarTasks(handler::post, handler::removeCallbacks, 1)
    },
) {
    data class Snapshot(val subscriptionId: Int, val dataEnabled: Boolean?)
    private val switcherName = "com.android.internal.telephony.data.PhoneSwitcher"
    private val phoneName = "com.android.internal.telephony.Phone"
    private val settingsName = "com.android.internal.telephony.data.DataSettingsManager"
    private val switcherType = m.type(switcherName)
    private val activeSub = m.method(switcherName, "getActiveDataSubId", "int")
    // A current active subscription does not depend on data settings initialization or layout.
    // Resolve this optional route during preparation; only an overall-data read consumes it.
    private val data = runCatching { Data(m) }
    private inner class Data(m: SystemBarMembers) {
        val phoneType = m.type(phoneName)
        val settingsType = m.type(settingsName)
        val preferredPhone = m.field(switcherName, "mPreferredDataPhoneId", "int")
        val subscriptions = m.field(switcherName, "mPhoneSubscriptions", "int[]")
        val dataSettings = m.method(phoneName, "getDataSettingsManager", settingsName)
        val initialized = m.method(settingsName, "isDataInitialized", "boolean")
        val enabled = m.method(settingsName, "isDataEnabled", "boolean")
        val settingsSub = m.field(settingsName, "mSubId", "int")
        val settingsPhone = m.field(settingsName, "mPhone", phoneName)
    }
    private val looper = m.method("android.os.Handler", "getLooper", "android.os.Looper")
    private val active = HashSet<SystemBarTasks>()
    private val lock = Any()
    init { require(capacity > 0) }
    val idle: Boolean get() = synchronized(lock) { active.isEmpty() }
    private fun unavailable(): Nothing = throw CapabilityUnavailable("活动数据订阅或电话数据来源尚未就绪或已变化")

    fun read(timeoutMs: Long = 2000): Snapshot = read(timeoutMs, true)
    fun readActiveSubscription(timeoutMs: Long = 2000): Int = read(timeoutMs, false).subscriptionId

    private fun read(timeoutMs: Long, includeData: Boolean): Snapshot {
        require(timeoutMs >= 0)
        val lease = retain()
        var transferred = false
        try {
            val source = switcher()
            if (!switcherType.isInstance(source)) unavailable()
            val sourcePhones = if (includeData) phones() ?: unavailable() else null
            if (sourcePhones != null && sourcePhones.size > 64) unavailable()
            val sourceLooper = looper.call(source) ?: unavailable()
            val tasks = queue(requireNotNull(source))
            synchronized(lock) {
                if (active.size >= capacity) throw RejectedExecutionException("电话磁贴读取队列已满")
                active += tasks
            }
            tasks.whenClosed {
                synchronized(lock) { active.remove(tasks) }
                lease.close()
            }
            transferred = true
            return tasks.use {
                val result = tasks.submit {
                    // Only local committed fields/getters run here; no Binder, settings or factory lookup.
                    if (looper.call(source) !== sourceLooper) unavailable()
                    val sub = activeSub.call(source) as Int
                    if (sub == -1) return@submit Snapshot(-1, null)
                    if (sub < 0 || sub == Int.MAX_VALUE) unavailable()
                    if (!includeData) return@submit Snapshot(sub, null)
                    with(data.getOrThrow()) {
                        val ids = subscriptions.get(source) as? IntArray ?: unavailable()
                        val index = preferredPhone.getInt(source)
                        if (ids.size > 64 || index !in ids.indices || index !in requireNotNull(sourcePhones).indices ||
                            ids[index] != sub || ids.count { it == sub } != 1) unavailable()
                        val phone = requireNotNull(sourcePhones)[index]
                        if (!phoneType.isInstance(phone) || looper.call(phone) !== sourceLooper) unavailable()
                        val settings = dataSettings.call(phone)
                        if (!settingsType.isInstance(settings)) unavailable()
                        fun validate() {
                            if (activeSub.call(source) != sub || subscriptions.get(source) !== ids ||
                                preferredPhone.getInt(source) != index || ids[index] != sub ||
                                requireNotNull(sourcePhones)[index] !== phone || dataSettings.call(phone) !== settings ||
                                looper.call(settings) !== sourceLooper || settingsPhone.get(settings) !== phone ||
                                settingsSub.getInt(settings) != sub || initialized.call(settings) != true) unavailable()
                        }
                        validate()
                        val value = enabled.call(settings) as Boolean
                        validate()
                        Snapshot(sub, value)
                    }
                }
                val value = try { result.future.get(timeoutMs, TimeUnit.MILLISECONDS) }
                catch (failure: ExecutionException) { throw (failure.cause ?: failure) }
                catch (failure: InterruptedException) { Thread.currentThread().interrupt(); throw failure }
                if (switcher() !== source || (includeData && phones() !== sourcePhones)) unavailable()
                value
            }
        } finally { if (!transferred) lease.close() }
    }
}

private fun Method.call(receiver: Any?): Any? = try { invoke(receiver) }
catch (failure: InvocationTargetException) { throw failure.targetException }
