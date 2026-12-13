package com.hewei.hukori.hook

import android.app.AlarmManager
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper

/** Event-driven registration off the display/WM thread. No worker exists without a deadline. */
internal class ScreenDeadlineAlarm(context: Context, private val sourceName: String = "screen", private val failure: (Throwable) -> Unit) : AutoCloseable {
    private data class Request(val at: Long?, var fire: () -> Unit)
    private inner class Worker(sourceName: String) {
        var handler: Handler? = null
        val thread = object : HandlerThread("hukori-$sourceName-deadline") {
            override fun onLooperPrepared() {
                synchronized(lock) {
                    handler = Handler(requireNotNull(Looper.myLooper()))
                    if (worker === this@Worker) post(this@Worker)
                }
            }
        }
        var installed: AlarmManager.OnAlarmListener? = null
    }
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val lock = Any()
    private var worker: Worker? = null
    private val retiring = HashSet<Worker>()
    private var pending = false
    private var closed = false
    private var requested = Request(null) {}
    private var cleanupFailure: Throwable? = null

    fun replace(at: Long?, fire: () -> Unit) = replaceCurrent({ at }, fire)

    /** Read a cheap controller deadline under the registration lock to order concurrent effects. */
    fun replaceCurrent(deadline: () -> Long?, fire: () -> Unit) = synchronized(lock) {
        if (closed) return@synchronized
        val at = deadline()
        // Reap only on real business updates; retain every still-alive retiring worker for close.
        retiring.removeAll { !it.thread.isAlive }
        if (requested.at == at && cleanupFailure == null) {
            requested.fire = fire
            return@synchronized
        }
        requested = Request(at, fire)
        if (worker == null && at == null) return@synchronized
        // Starting the Looper is asynchronous; never call getLooper() on a source callback.
        val current = worker ?: Worker(sourceName).also { worker = it; it.thread.start() }
        post(current)
    }
    private fun post(current: Worker) {
        if (pending) return
        val handler = current.handler ?: return // onLooperPrepared posts the latest request once.
        pending = true
        if (!handler.post { apply(current) }) {
            pending = false
            val error = IllegalStateException("计时线程未接受调度")
            cleanupFailure = error
            runCatching { failure(error) }
        }
    }
    private fun apply(current: Worker) {
        val next = synchronized(lock) {
            if (worker !== current) return
            requested
        }
        // Cancellation/registration can call Binder. Keep it outside the display callback's lock.
        var error: Throwable? = null
        try {
            current.installed?.let(alarms::cancel); current.installed = null
            if (next.at != null) {
                val listener = AlarmManager.OnAlarmListener {
                    val fire = synchronized(lock) {
                        if (!closed && worker === current && requested === next) {
                            current.installed = null
                            requested = Request(null) {}
                            next.fire
                        } else null
                    }
                    try { fire?.let { runCatching(it).onFailure(failure) } }
                    finally { synchronized(lock) { if (worker === current) post(current) } }
                }
                current.installed = listener
                alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, next.at, "Hukori $sourceName duration", listener, current.handler)
            }
        } catch (failure: Throwable) { error = failure }
        synchronized(lock) {
            pending = false
            cleanupFailure = error
            if (requested !== next) post(current)
            else if (error == null && next.at == null) {
                worker = null
                requested = Request(null) {}
                retiring += current
                current.thread.quitSafely()
            }
            // Failure alone never schedules a retry. Keep its owner for a real update/close.
        }
        error?.let { runCatching { failure(it) } }
    }
    override fun close() {
        val currents = synchronized(lock) {
            closed = true
            requested = Request(null) {}
            worker?.also(::post)
            (retiring + listOfNotNull(worker)).toList()
        }
        check(currents.none { Thread.currentThread() === it.thread }) { "计时线程不能等待自身退出" }
        currents.forEach { it.thread.join(2000) }
        synchronized(lock) { cleanupFailure?.let { throw it } }
        check(currents.none { it.thread.isAlive }) { "计时调度尚未退出" }
        synchronized(lock) { retiring.removeAll(currents.toSet()) }
    }
}
