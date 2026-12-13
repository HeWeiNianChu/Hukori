package com.hewei.hukori.hook

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.IBinder
import android.os.SystemClock
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method

/** One final-mode observation point shared by ordinary system requests and screen-off control. */
internal class SystemPanelObserver(context: Context, private val access: PanelDisplayPort,
    private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable) : AutoCloseable {
    fun interface Transform { fun call(token: IBinder, requested: Int, proceed: (Int) -> Any?): Any? }
    @Volatile var transform: Transform? = null
    @Volatile var observe: ((Int?, Long) -> Unit)? = null
    @Volatile var failure: ((String) -> Unit)? = null
    private val dm = context.getSystemService(DisplayManager::class.java)
    private var handle: AutoCloseable? = null
    @Volatile private var mainToken: IBinder? = null
    @Volatile private var mainPhysical: Long? = null
    private val lock = Any()
    private var lastMode: Int? = null
    private val stateListeners = LinkedHashSet<(Int?) -> Unit>()
    fun observeMode(callback: (Int?) -> Unit): AutoCloseable = synchronized(lock) {
        check(watching && handle != null) { "主屏状态源尚未准备" }
        require(stateListeners.size < 128)
        stateListeners += callback
        try { callback(lastMode) } catch (t: Throwable) { stateListeners -= callback; throw t }
        AutoCloseable { synchronized(lock) { stateListeners -= callback } }
    }
    private fun publishMode(mode: Int?, at: Long) {
        observe?.invoke(mode, at)
        stateListeners.forEach { listener -> runCatching { listener(mode) } }
    }
    @Volatile private var watching = false
    private var listenerRegistered = false
    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) { if (id == 0) refresh() }
        override fun onDisplayRemoved(id: Int) { if (id == 0) refresh() }
        override fun onDisplayChanged(id: Int) { if (id == 0) refresh() }
    }
    @Synchronized fun start(requireMain:Boolean=true) {
        if (watching && handle != null) { refresh(); return }
        // A failed initial installation can be retried by a real configuration event.
        // Retain callbacks and the action owner's transform while releasing only failed handles.
        releaseHandles()
        // Resolve topology methods and the initial token before entering any display callback.
        fun main():PanelDisplayAccess.Main? = try { access.main() } catch(t:Exception) {
            if(requireMain)throw t
            runCatching { failure?.invoke("主屏幕状态不可用：${t.message}");synchronized(lock) { publishMode(null,SystemClock.elapsedRealtime()) } }
            null
        }
        // A verified secondary-panel writer does not depend on the main timeline's identity.
        // Its independent observation failure remains visible to screen event consumers.
        val initial = main()
        val dispatchHandler = access.uiHandler
        synchronized(lock) { mainToken = initial?.token; mainPhysical = initial?.physicalId; lastMode = null }
        watching = true
        try {
            handle = install(access.setPower, "hukori.device.screen.power", XposedInterface.Hooker { chain ->
                val token = chain.getArg(0) as? IBinder
                if (token == null) chain.proceed() else {
                    val requested = chain.getArg(1) as Int
                    val control = transform
                    PanelModeSubmission.run(requested,
                        control?.let { { mode, proceed -> it.call(token, mode, proceed) } },
                        { mode -> if (mode == requested) chain.proceed() else chain.proceed(arrayOf(token, mode)) },
                        { mode ->
                            // Observation failures must never change the original method's result/exception.
                            runCatching { if (watching && token == mainToken) synchronized(lock) {
                                if (watching && token == mainToken) {
                                    lastMode = mode; publishMode(mode, SystemClock.elapsedRealtime())
                                }
                            } }.onFailure { runCatching { failure?.invoke("屏幕状态采集失败：${it.javaClass.simpleName}") } }
                        })
                }
            })
            listenerRegistered = true
            dm.registerDisplayListener(listener, dispatchHandler)
            synchronized(lock) {
                if (lastMode == null) {
                    val current = main()
                    if (current?.token == mainToken) {
                        lastMode = current?.initialMode
                        publishMode(lastMode, SystemClock.elapsedRealtime())
                    }
                }
            }
            refresh()
        } catch (t: Throwable) {
            watching = false
            synchronized(lock) { mainToken = null; mainPhysical = null; lastMode = null }
            try { releaseHandles() } catch (cleanup: Throwable) { if (cleanup !== t) t.addSuppressed(cleanup) }
            throw t
        }
    }
    private fun refresh() {
        if (!watching) return
        runCatching {
            val primary = access.main()
            val token = primary?.token
            synchronized(lock) {
                if (!watching) return@synchronized
                if (token != mainToken || primary?.physicalId != mainPhysical || lastMode == null && primary != null) {
                    publishMode(null, SystemClock.elapsedRealtime())
                    mainToken = token; mainPhysical = primary?.physicalId; lastMode = null
                    // This is a baseline, never an invented ON edge.
                    if (primary != null && token != null) {
                        lastMode = primary.initialMode
                        publishMode(lastMode, SystemClock.elapsedRealtime())
                    }
                }
            }
        }.onFailure { error -> synchronized(lock) {
            if (watching) {
                lastMode = null; publishMode(null, SystemClock.elapsedRealtime())
                failure?.invoke("主屏幕状态不可用：${error.message}")
            }
        } }
    }
    @Synchronized override fun close() {
        watching = false
        transform = null; observe = null; failure = null
        synchronized(lock) { mainToken = null; mainPhysical = null; lastMode = null; publishMode(null, SystemClock.elapsedRealtime()); stateListeners.clear() }
        releaseHandles()
    }
    private fun releaseHandles() {
        SourceResources.closeAll(AutoCloseable {
            if (listenerRegistered) { dm.unregisterDisplayListener(listener); listenerRegistered = false }
        }, AutoCloseable { handle?.close(); handle = null })
    }
}
