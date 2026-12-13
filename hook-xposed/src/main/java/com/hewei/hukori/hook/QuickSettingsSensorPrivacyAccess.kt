package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/** Explicit-user snapshot of the two original privacy states under their original atomic scope. */
internal class QuickSettingsSensorPrivacyAccess(m: SystemBarMembers, private val service: () -> Any?) {
    private val name = "com.android.server.sensorprivacy.SensorPrivacyService\$SensorPrivacyServiceImpl"
    private val serviceType = m.type(name)
    private val controllerName = "com.android.server.sensorprivacy.SensorPrivacyStateController"
    private val controllerType = m.type(controllerName)
    private val controller = m.field(name, "mSensorPrivacyStateController", controllerName)
    private val atomic = m.method(controllerName, "atomic", "void", "java.lang.Runnable")
    private val stateName = "com.android.server.sensorprivacy.SensorState"
    private val state = m.method(controllerName, "getState", stateName, "int", "int", "int")
    private val enabled = m.method(stateName, "isEnabled", "boolean")
    private val software = m.field("android.hardware.SensorPrivacyManager", "TOGGLE_TYPE_SOFTWARE", "int").getInt(null)
    private val hardware = m.field("android.hardware.SensorPrivacyManager", "TOGGLE_TYPE_HARDWARE", "int").getInt(null)
    private val microphone = m.field("android.hardware.SensorPrivacyManager\$Sensors", "MICROPHONE", "int").getInt(null)
    private val camera = m.field("android.hardware.SensorPrivacyManager\$Sensors", "CAMERA", "int").getInt(null)

    fun read(user: Int, sensor: Int): Boolean {
        require(user >= 0 && (sensor == microphone || sensor == camera))
        val selected = service()
        if (!serviceType.isInstance(selected)) throw CapabilityUnavailable("传感器隐私本地来源未匹配")
        val owner = controller.get(selected)
        if (!controllerType.isInstance(owner)) throw CapabilityUnavailable("传感器隐私状态控制器未就绪")
        var result: Boolean? = null
        atomic.call(owner, Runnable {
            // Only the original bounded in-memory operations run while its lock is held.
            val soft = state.call(owner, software, user, sensor)
                ?: throw CapabilityUnavailable("软件传感器隐私状态缺失")
            val hard = state.call(owner, hardware, user, sensor)
                ?: throw CapabilityUnavailable("硬件传感器隐私状态缺失")
            result = (enabled.call(soft) as Boolean) or (enabled.call(hard) as Boolean)
        })
        if (service() !== selected || controller.get(selected) !== owner)
            throw CapabilityUnavailable("传感器隐私来源在读取期间变化")
        return result ?: throw CapabilityUnavailable("传感器隐私原子读取未返回")
    }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (failure: InvocationTargetException) { throw failure.targetException }
