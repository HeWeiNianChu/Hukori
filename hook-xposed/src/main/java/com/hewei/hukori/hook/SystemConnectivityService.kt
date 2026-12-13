package com.hewei.hukori.hook

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.hewei.hukori.runtime.*

internal class SystemConnectivityService(context: Context, loader: ClassLoader, user: () -> Int) : AutoCloseable {
    private val scheduler = ConnectivityExecutors()
    private val port = SystemConnectivityPort(context, loader, Handler(Looper.getMainLooper()), scheduler)
    val sources = ConnectivitySources(port, scheduler) { android.util.Log.e("HukoriConnectivity", "Connectivity subscription cleanup failed; owner retained", it) }
    private val controller = ConnectivityController(sources, scheduler, user)
    fun register(handlers: CapabilityHandlers, host: RuntimeHost) = ConnectivityRuntime.register(handlers, host, controller)
    fun reset() = controller.reset()
    fun isIdle() = controller.pendingCount == 0 && scheduler.activeCount == 0 && scheduler.queuedCount == 0 && sources.cleanupFailureCount == 0
    override fun close() { sources.released.whenComplete { _, _ -> scheduler.close() }; controller.close() }
}
