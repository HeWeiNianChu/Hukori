package com.hewei.hukori.hook

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import java.util.concurrent.TimeUnit
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicBoolean

/** A process-owned window Looper. Frame work never runs on system_server's main Looper. */
internal class HukoriRuntimeUi : AutoCloseable {
    private val closed = AtomicBoolean()
    @Volatile var failure: Throwable? = null
        private set
    @Volatile var composeStarted = false
        private set
    private val thread = HandlerThread("hukori-runtime-ui", Process.THREAD_PRIORITY_DISPLAY).apply {
        uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
            failure = error
            android.util.Log.e("HukoriRuntimeUi", "Window Looper stopped; resources remain owned", error)
        }
        start()
    }
    val handler = Handler(thread.looper)
    val surfaceIo = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(64),
        { work -> worker("hukori-window-surface", work) }).apply { allowCoreThreadTimeOut(true) }
    fun worker(name: String, work: Runnable) = Thread(work, name).apply {
        isDaemon = true
        uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error ->
            failure = error
            android.util.Log.e("HukoriRuntimeUi", "Owned window worker failed; retirement remains unconfirmed", error)
        }
    }
    fun composeStarting() { check(Looper.myLooper() == handler.looper); composeStarted = true }
    fun checkReady() { check(!closed.get() && failure == null && thread.isAlive) { "本地窗口线程不可用：${failure?.message.orEmpty()}" } }
    override fun close() { closed.set(true); surfaceIo.shutdown(); thread.quitSafely() }
    fun awaitClosed(timeoutMs: Long): Boolean {
        if (Thread.currentThread() === thread) return false
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        thread.join(timeoutMs.coerceAtLeast(1))
        return !thread.isAlive && surfaceIo.awaitTermination((end - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
    }
}
