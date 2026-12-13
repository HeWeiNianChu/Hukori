package com.hewei.hukori.hook

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.hardware.input.InputManager
import android.os.Handler
import android.os.PowerManager
import android.view.ViewConfiguration

/** Platform resources owned by the source, separated from the input/Hook adapter for ART tests. */
internal interface KeyInputEnvironment {
    data class Device(val internal: Boolean, val descriptor: String)
    val touchSlop: Float
    val interactive: Boolean
    val unlocked: Boolean
    val deviceIds: IntArray
    fun device(id: Int): Device?
    fun registerDevices(listener: InputManager.InputDeviceListener, handler: Handler)
    fun unregisterDevices(listener: InputManager.InputDeviceListener)
    fun registerReceiver(receiver: BroadcastReceiver, filter: IntentFilter, handler: Handler)
    fun unregisterReceiver(receiver: BroadcastReceiver)
    fun acquireWake(timeout: Long)
    fun releaseWake()
    val wakeHeld: Boolean
}

internal class AndroidKeyInputEnvironment(private val context: Context) : KeyInputEnvironment {
    private val inputs = context.getSystemService(InputManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val wake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hukori:key-deadline")
        .apply { setReferenceCounted(false) }
    override val touchSlop get() = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    override val interactive get() = power.isInteractive
    override val unlocked get() = !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
    override val deviceIds get() = inputs.inputDeviceIds
    override fun device(id: Int) = inputs.getInputDevice(id)?.let { KeyInputEnvironment.Device(!it.hukoriExternal, it.descriptor) }
    override fun registerDevices(listener: InputManager.InputDeviceListener, handler: Handler) = inputs.registerInputDeviceListener(listener, handler)
    override fun unregisterDevices(listener: InputManager.InputDeviceListener) = inputs.unregisterInputDeviceListener(listener)
    override fun registerReceiver(receiver: BroadcastReceiver, filter: IntentFilter, handler: Handler) { context.registerReceiver(receiver, filter, null, handler) }
    override fun unregisterReceiver(receiver: BroadcastReceiver) = context.unregisterReceiver(receiver)
    override fun acquireWake(timeout: Long) = wake.acquire(timeout)
    override fun releaseWake() { if(wake.isHeld)wake.release() }
    override val wakeHeld get() = wake.isHeld
}
