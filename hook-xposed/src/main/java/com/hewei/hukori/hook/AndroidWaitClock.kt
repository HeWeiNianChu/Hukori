package com.hewei.hukori.hook

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.hewei.hukori.runtime.WaitClock
import java.util.concurrent.atomic.AtomicBoolean

/** One-shot elapsed deadlines include deep sleep. No tick or periodic state query. */
internal class AndroidWaitClock(private val context: Context, private val handler: Handler) : WaitClock, AutoCloseable {
    private val gate = Any()
    private val registrations = LinkedHashSet<Registration>()
    private var closed = false
    private val alarms = requireNotNull(context.getSystemService(AlarmManager::class.java))
    private val contracts by lazy {
        TimeAlarmContracts.validate(Process.myUid(), context.applicationInfo.uid, context.hukoriOpPackageName)
        TimeAlarmContracts.prepare(javaClass.classLoader!!, AlarmManager::class.java.classLoader, context.javaClass).also { it.checkPermission(alarms) }
    }
    // One shared, bounded handoff lock. An idle wait holds zero references.
    private val wakeGate = Any()
    private val wakeDelegate = lazy { context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hukori:condition-delivery").apply { setReferenceCounted(false) } }
    private val wake by wakeDelegate
    private var wakeOwners = 0
    private inner class Registration(private val open: () -> Unit, private val release: () -> Unit) : AutoCloseable {
        private val operation = Any() // serializes only this registration's platform operations
        @Volatile var active = true; private set
        private var registered = false
        fun start() = synchronized(operation) {
            if (!active) return@synchronized
            registered = true // uncertain registration is still owned if the platform throws
            try { open() } catch (t: Throwable) { try { close() } catch (cleanup: Throwable) { t.addSuppressed(cleanup) }; throw t }
        }
        fun fired(callback: () -> Unit) {
            val accepted = synchronized(operation) {
                if (!active) false else { active = false; registered = false; true }
            }
            if (accepted) {
                synchronized(gate) { registrations -= this }
                runCatching(callback) // never propagate an engine failure into a system callback
            }
        }
        override fun close() = synchronized(operation) {
            active = false
            if (registered) { release(); registered = false }
            synchronized(gate) { registrations -= this }
        }
    }
    private fun own(value: Registration): Registration {
        synchronized(gate) { check(!closed); require(registrations.size < 512) { "等待截止超过预算" }; registrations += value }
        value.start() // no global management lock across platform calls
        return value
    }
    override fun elapsedMillis() = SystemClock.elapsedRealtime()
    override fun at(elapsedMillis: Long, callback: () -> Unit): AutoCloseable {
        contracts
        lateinit var registration: Registration
        val listener = AlarmManager.OnAlarmListener { registration.fired(callback) }
        registration = Registration(
            { alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedMillis, "Hukori condition wait", listener, handler) },
            { alarms.cancel(listener) })
        return own(registration)
    }
    override fun changes(callback: () -> Unit): AutoCloseable {
        contracts
        lateinit var registration: Registration
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (registration.active && intent.action in TimeAlarmContracts.actions) runCatching(callback)
            }
        }
        registration = Registration(
            { contracts.registerClock(context, receiver, IntentFilter().apply { TimeAlarmContracts.actions.forEach(::addAction) }, handler) },
            { contracts.unregisterClock(context, receiver) })
        return own(registration)
    }
    override fun deliveryLease(): AutoCloseable {
        synchronized(wakeGate) {
            check(!synchronized(gate) { closed })
            if (!wake.isHeld) wake.acquire(10_000)
            wakeOwners++
        }
        val ended = AtomicBoolean()
        return AutoCloseable { if (ended.compareAndSet(false, true)) synchronized(wakeGate) {
            check(wakeOwners > 0); wakeOwners--
            if (wakeOwners == 0 && wake.isHeld) wake.release()
        } }
    }
    override fun close() {
        val pending = synchronized(gate) { closed = true; registrations.toTypedArray() }
        try { SourceResources.closeAll(*pending) }
        finally { synchronized(wakeGate) { if (wakeDelegate.isInitialized() && wakeOwners == 0 && wake.isHeld) wake.release() } }
    }
}
