package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Platform calls are made only by the existing bounded control worker. */
interface SensorAccess : AutoCloseable {
    val valid: Boolean get() = true
    fun prepare(sensor: SensorCapabilities.Sensor, user: Int, writing: Boolean) {}
    fun privacy(sensor: SensorCapabilities.Sensor, user: Int): Boolean
    fun setPrivacy(sensor: SensorCapabilities.Sensor, user: Int, enabled: Boolean)
    fun applicationUid(packageName: String, user: Int): Int
    fun uidActive(uid: Int): Boolean
    fun overrideUid(uid: Int, active: Boolean?)
    override fun close() {}
}

data class SensorSnapshot(val sensor: SensorCapabilities.Sensor, val user: Int?, val packageName: String?, val uid: Int?, val state: String) {
    fun result(operation: String? = null): Map<String, Any?> = linkedMapOf<String, Any?>(
        "sensor" to sensor.key, "status" to if (operation == null) "READ" else "CONFIRMED",
        "state" to state, "userId" to user).apply {
        if (packageName != null) { put("packageName", packageName); put("uid", uid) }
        if (operation != null) put("operation", operation)
    }
}

class SensorControlBinding(private val access: SensorAccess, private val executionUser: Int,
    private val userForPlan: (SystemControlPlan, Int) -> Int = SensorCapabilities::selectedUser) : SystemControlBinding {
    override val valid get() = access.valid
    private fun target(plan: SystemControlPlan): Triple<SensorCapabilities.Sensor, Int, Int?> {
        val sensor = SensorCapabilities.sensor(plan.provider)
        val user = userForPlan(plan, executionUser)
        access.prepare(sensor, user, SensorCapabilities.isControl(plan.provider))
        val uid = if (sensor == SensorCapabilities.Sensor.APP) access.applicationUid(plan.text("packageName"), user) else null
        if (uid != null && (uid < 0 || uid / 100000 != user || uid % 100000 !in 10000..19999))
            throw CapabilityUnavailable("应用 UID 不属于所选用户的普通应用，不能控制其传感器策略")
        return Triple(sensor, user, uid)
    }
    private fun snapshot(plan: SystemControlPlan, sensor: SensorCapabilities.Sensor, user: Int, uid: Int?): SensorSnapshot {
        val state = if (uid != null) { if (access.uidActive(uid)) "ACTIVE" else "IDLE" }
            else if (access.privacy(sensor, user)) "ON" else "OFF"
        return SensorSnapshot(sensor, user.takeUnless { sensor == SensorCapabilities.Sensor.ALL },
            plan.text("packageName").takeIf { uid != null }, uid, state)
    }
    override fun read(plan: SystemControlPlan, token: RunToken): SensorSnapshot {
        token.check(); val (sensor, user, uid) = target(plan); token.check()
        return snapshot(plan, sensor, user, uid)
    }
    override fun matches(plan: SystemControlPlan, value: Any) = (value as SensorSnapshot).state == plan.text("state")
    override fun sampleKey(plan: SystemControlPlan): Any = Triple(SensorCapabilities.sensor(plan.provider),
        userForPlan(plan, executionUser), plan.text("packageName"))
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        if (!SensorCapabilities.isControl(plan.provider)) return read(plan, token).result()
        token.check(); val (sensor, user, uid) = target(plan)
        val operation = plan.text("operation")
        val expected: String?
        val desired: Boolean?
        if (uid != null) {
            desired = when (operation) { "IDLE" -> false; "ACTIVE" -> true; "RESET" -> null; else -> error("未知 UID 操作") }
            expected = desired?.let { if (it) "ACTIVE" else "IDLE" }
        } else {
            desired = when (operation) { "ENABLE" -> true; "DISABLE" -> false; "TOGGLE" -> !access.privacy(sensor, user); else -> error("未知隐私操作") }
            expected = if (desired) "ON" else "OFF"
        }
        token.check()
        check(userForPlan(plan, executionUser) == user) { "传感器所属用户已变更" }
        // No fallback or retry after entering a setter: even a thrown call may have submitted.
        try {
            if (uid != null) access.overrideUid(uid, desired) else access.setPrivacy(sensor, user, requireNotNull(desired))
        } catch (failure: Exception) {
            throw CapabilityUnavailable("传感器请求未得到完成确认，结果可能未知；不会自动重试", failure)
        }
        token.check()
        val actual = try { snapshot(plan, sensor, user, uid) } catch (failure: Exception) {
            throw CapabilityUnavailable("传感器请求已返回，但控制状态读取失败，结果未知", failure)
        }
        if (expected != null && actual.state != expected) throw CapabilityUnavailable("系统未确认目标传感器状态（期望 $expected，当前 ${actual.state}）")
        return actual.result(operation)
    }
    override fun close() = access.close()
}
