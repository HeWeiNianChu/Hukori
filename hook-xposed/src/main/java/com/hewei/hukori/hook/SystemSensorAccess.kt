package com.hewei.hukori.hook

import android.content.Context
import android.content.pm.PackageManager
import com.hewei.hukori.model.SensorCapabilities.Sensor
import com.hewei.hukori.runtime.*

internal class SystemSensorAccess(private val context: Context, private val loader: ClassLoader, private val app: Boolean) : SensorAccess {
    private val access = SystemControlAccess(loader)
    private var service: SystemControlAccess.Service? = null
    private var calls: SensorPrivacyCalls? = null
    private var uidPolicy: SystemSensorUidPolicy? = null
    private var constants: Triple<Int, Int, Int>? = null
    private var closed = false
    private val userManager by lazy { requireNotNull(context.getSystemService(android.os.UserManager::class.java)) }
    private val userInfo by lazy { access.type("android.os.UserManager").getMethod("getUserInfo", Int::class.javaPrimitiveType).apply {
        require(returnType.name == "android.content.pm.UserInfo"); isAccessible = true
    } }
    override fun prepare(sensor: Sensor, user: Int, writing: Boolean) {
        check(!closed)
        if (sensor != Sensor.ALL && userInfo.invoke(userManager, user) == null) throw CapabilityUnavailable("所选用户不存在：$user")
        if (sensor == Sensor.APP) {
            val policy = policy()
            if (writing && !policy.writable) throw CapabilityUnavailable("UID 只读契约已匹配，但未找到 override 写入入口")
        } else {
            if (sensor != Sensor.ALL) constants()
            privacy().prepare(sensor == Sensor.ALL, writing)
        }
    }
    override val valid get() = !closed && service?.valid != false
    private fun privacy(): SensorPrivacyCalls {
        check(!closed && !app)
        calls?.let { return it }
        val service = access.service("sensor_privacy", "android.hardware.ISensorPrivacyManager")
        try {
            val localType = try { access.type("android.hardware.SensorPrivacyManagerInternal") } catch (_: ClassNotFoundException) { null }
            val local = if (localType != null) access.type("com.android.server.LocalServices").getMethod("getService", Class::class.java).invoke(null, localType) else null
            return SensorPrivacyCalls(service.api, service.type, local, localType).also { this.service = service; calls = it }
        } catch (t: Throwable) { service.close(); throw t }
    }
    private fun constants(): Triple<Int, Int, Int> = constants ?: run {
        fun value(owner: String, name: String) = access.type(owner).getField(name).also { require(it.type == Int::class.javaPrimitiveType) }.getInt(null)
        Triple(value("android.hardware.SensorPrivacyManager\$Sources", "OTHER"),
            value("android.hardware.SensorPrivacyManager\$Sensors", "MICROPHONE"), value("android.hardware.SensorPrivacyManager\$Sensors", "CAMERA"))
    }.also { constants = it }
    override fun privacy(sensor: Sensor, user: Int): Boolean = if (sensor == Sensor.ALL) privacy().readAll()
        else privacy().read(user, if (sensor == Sensor.MICROPHONE) constants().second else constants().third)
    override fun setPrivacy(sensor: Sensor, user: Int, enabled: Boolean) {
        if (sensor == Sensor.ALL) privacy().writeAll(enabled)
        else privacy().write(user, constants().first, if (sensor == Sensor.MICROPHONE) constants().second else constants().third, enabled)
    }
    override fun applicationUid(packageName: String, user: Int): Int {
        check(!closed && app)
        return try { access.context(context, user).packageManager.getApplicationInfo(packageName, 0).uid }
        catch (missing: PackageManager.NameNotFoundException) { throw CapabilityUnavailable("所选用户未安装应用：$packageName", missing) }
    }
    private fun policy(): SystemSensorUidPolicy {
        check(!closed && app)
        return uidPolicy ?: SystemSensorUidPolicy.prepare(loader).also { uidPolicy = it }
    }
    override fun uidActive(uid: Int) = policy().active(uid)
    override fun overrideUid(uid: Int, active: Boolean?) = policy().override(uid, active)
    override fun close() {
        uidPolicy?.close(); uidPolicy = null
        service?.close(); service = null; calls = null; constants = null; closed = true
    }
}
