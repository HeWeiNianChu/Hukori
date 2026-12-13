package com.hewei.hukori.hook

import android.app.AlarmManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import com.hewei.hukori.model.ApplicationActions
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.runtime.*

/** No engine worker or wakelock held during the wait. Main looper is borrowed only for a bounded delivery. */
internal class DelayControls(private val context: Context, private val after: (Long, () -> Unit) -> AutoCloseable) : InteractionAction() {
    private val failedCleanup = java.util.concurrent.ConcurrentHashMap.newKeySet<AutoCloseable>()
    override val valid get() = failedCleanup.isEmpty()
    private fun registration(release: () -> Unit): AutoCloseable = object : AutoCloseable {
        override fun close() {
            try { release(); failedCleanup.remove(this) }
            catch(t: Throwable) { failedCleanup.add(this); throw t }
        }
    }
    override fun close() {
        var failure: Throwable? = null
        failedCleanup.toList().forEach { owned -> try { owned.close() }
            catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) } }
        failure?.let { throw it }
    }
    private val handler = Handler(Looper.getMainLooper())
    private val alarms by lazy {
        TimeAlarmContracts.validate(Process.myUid(), context.applicationInfo.uid, context.packageName)
        val contract = TimeAlarmContracts.prepare(javaClass.classLoader!!, AlarmManager::class.java.classLoader, context.javaClass)
        requireNotNull(context.getSystemService(AlarmManager::class.java)).also(contract::checkPermission)
    }
    private val power by lazy { requireNotNull(context.getSystemService(PowerManager::class.java)) }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        val duration = ApplicationActions.durationMillis(plan.text("duration"), plan.text("unit"))
        val began = SystemClock.elapsedRealtime()
        val wakeup = plan.text("mode") == "WAKEUP"
        fun output() = mapOf("status" to "COMPLETED", "mode" to plan.text("mode"), "requestedMillis" to duration,
            "elapsedMillis" to (SystemClock.elapsedRealtime() - began))
        token.check()
        if(duration == 0L) return output()
        // Resolve services before scheduling; no side-effect fallback after submission.
        val manager = if(wakeup) alarms else null
        val wake = if(wakeup) power else null
        val action = OneShotAction(token) {
            if(wake == null) output() else {
                val lease = wake.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hukori:delay-resume")
                lease.setReferenceCounted(false)
                lease.acquire(10_000)
                ResumedActionResult(output()) { if(lease.isHeld) lease.release() }
            }
        }
        if(manager == null) {
            // Scheduled executor parks once; it neither polls state nor holds an engine worker.
            try { action.attach(after(duration, action::deliver)) } catch(t: Throwable) { action.fail(t) }
        } else {
            val listener = AlarmManager.OnAlarmListener(action::deliver)
            try {
                val at = Math.addExact(began, duration)
                // Attach before the Binder call so partially accepted registration can be removed.
                action.attach(registration { manager.cancel(listener) })
                manager.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, "Hukori delay", listener, handler)
            } catch(t: Throwable) { action.fail(t) }
        }
        return action.pending()
    }
}
