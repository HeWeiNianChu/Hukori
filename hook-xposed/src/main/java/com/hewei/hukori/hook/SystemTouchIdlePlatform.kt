package com.hewei.hukori.hook

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Handler
import android.view.MotionEvent
import com.hewei.hukori.discovery.SystemMethodQuery
import com.hewei.hukori.model.DeviceDisplay
import java.lang.reflect.Method

internal interface TouchIdlePlatform : AutoCloseable {
    /** A source-owned Handler on the borrowed system UiThread looper. */
    val handler: Handler
    fun displayId(event: MotionEvent): Int
    fun displays(): List<DeviceDisplay>
    fun observeDisplays(changed: () -> Unit): AutoCloseable
    fun observeTouches(capture: (MotionEvent) -> Unit, failed: (Throwable) -> Unit): AutoCloseable
}

internal class SystemTouchIdlePlatform(context: Context, private val loader: ClassLoader,
    private val install: (Method, (MotionEvent) -> Unit, (Throwable) -> Unit) -> AutoCloseable) : TouchIdlePlatform {
    companion object {
        val QUERY = SystemMethodQuery("touch-idle/pointer-dispatch/1", "com.android.server.wm.PointerEventDispatcher",
            "onInputEvent", "void", listOf(listOf("android.view.InputEvent")))
    }
    private val inputDisplay = HukoriTouchDisplayId()
    override fun displayId(event: MotionEvent) = inputDisplay.read(event)
    private val access = SystemDeviceAccess(context, loader)
    private val manager = requireNotNull(context.getSystemService(DisplayManager::class.java))
    private val listeners = SourceResources()
    override val handler: Handler
    init {
        val ui = Class.forName("com.android.server.UiThread", false, loader)
        val get = HukoriDeviceMembers.required(ui, "getHandler", Handler::class.java, true)
        handler = Handler((get.invoke(null) as Handler).looper)
    }
    override fun displays() = access.displays()
    override fun observeTouches(capture: (MotionEvent) -> Unit, failed: (Throwable) -> Unit): AutoCloseable =
        install(SystemSourceMethods(loader).service(QUERY), capture, failed)
    override fun observeDisplays(changed: () -> Unit): AutoCloseable {
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = changed()
            override fun onDisplayRemoved(displayId: Int) = changed()
            override fun onDisplayChanged(displayId: Int) = changed()
        }
        var registered = true
        val handle = AutoCloseable {
            if(registered) { manager.unregisterDisplayListener(listener); registered = false }
        }
        listeners.handles += handle
        manager.registerDisplayListener(listener, handler)
        return handle
    }
    override fun close() = SourceResources.closeAll(listeners, access)
}
