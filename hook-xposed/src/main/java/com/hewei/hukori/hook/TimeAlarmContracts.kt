package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Public listener contracts. Sample versions describe evidence, never runtime admission. */
internal object TimeAlarmContracts {
    val methods = listOf(
        SystemMethodDescriptor("android.app.AlarmManager", "setExact", listOf("int", "long", "java.lang.String", "android.app.AlarmManager\$OnAlarmListener", "android.os.Handler"), "void"),
        SystemMethodDescriptor("android.app.AlarmManager", "cancel", listOf("android.app.AlarmManager\$OnAlarmListener"), "void"),
    )
    val exactPermission = SystemMethodDescriptor("android.app.AlarmManager", "canScheduleExactAlarms", emptyList(), "boolean")
    val clockRegister = SystemMethodDescriptor("android.content.Context", "registerReceiver", listOf(
        "android.content.BroadcastReceiver", "android.content.IntentFilter", "java.lang.String", "android.os.Handler"), "android.content.Intent")
    val clockRegisterWithFlags = clockRegister.copy(parameters = clockRegister.parameters + "int")
    val clockUnregister = SystemMethodDescriptor("android.content.Context", "unregisterReceiver", listOf("android.content.BroadcastReceiver"), "void")
    const val notExportedField = "RECEIVER_NOT_EXPORTED"
    val binderSet = SystemMethodDescriptor("android.app.IAlarmManager\$Stub", "set", listOf(
        "java.lang.String", "int", "long", "long", "long", "int", "android.app.PendingIntent",
        "android.app.IAlarmListener", "java.lang.String", "android.os.WorkSource", "android.app.AlarmManager\$AlarmClockInfo"), "void")
    val actions = listOf("android.intent.action.TIME_SET", "android.intent.action.TIMEZONE_CHANGED")
    fun validate(processUid: Int, contextUid: Int, packageName: String) {
        require(processUid == 1000 && contextUid == 1000 && packageName == "android") { "时间触发器需要系统 UID 与系统 Context" }
    }

    /** No service calls, scanning or registration during resolution. Runs once per owned session. */
    fun prepare(loader: ClassLoader, expectedLoader: ClassLoader?, contextType: Class<*>): Prepared {
        methods.forEach { publicInstance(it.resolve(loader, expectedLoader)) }
        // Only a genuinely absent optional method is tolerated; malformed/foreign definitions fail.
        val permission = try { publicInstance(exactPermission.resolve(loader, expectedLoader)) }
        catch (_: NoSuchMethodException) { null }
        val base = Class.forName(clockRegister.owner, false, loader)
        check(base.classLoader === expectedLoader && contextType.classLoader === expectedLoader && base.isAssignableFrom(contextType)) {
            "loader_mismatch：时间接收器需要实际系统 Context"
        }
        fun resolve(contract: SystemMethodDescriptor): Method {
            fun type(name: String): Class<*> = when (name) {
                "int" -> Integer.TYPE
                "void" -> Void.TYPE
                else -> Class.forName(name, false, loader)
            }
            // Context's declarations are abstract. Resolve the public implementation, including
            // inherited implementations, on the actual system Context without enumerating classes.
            return contextType.getMethod(contract.name, *contract.parameters.map(::type).toTypedArray()).also {
                check(it.declaringClass.classLoader === expectedLoader && it.returnType == type(contract.result)) {
                    "signature_mismatch：${contract.owner}#${contract.name}"
                }
                publicInstance(it)
                it.isAccessible = true
            }
        }
        val flags = try {
            base.getField(notExportedField).let {
                check(it.declaringClass.classLoader === expectedLoader && it.type == Integer.TYPE &&
                    Modifier.isPublic(it.modifiers) && Modifier.isStatic(it.modifiers) && Modifier.isFinal(it.modifiers)) {
                    "signature_mismatch：Context#$notExportedField"
                }
                it.getInt(null).also { value -> check(value > 0) { "invalid_receiver_flag" } }
            }
        } catch (_: NoSuchFieldException) { null }
        val flagged = if (flags == null) null else try { resolve(clockRegisterWithFlags) }
        catch (_: NoSuchMethodException) { null }
        return Prepared(permission, flagged ?: resolve(clockRegister), if (flagged == null) null else flags, resolve(clockUnregister))
    }

    private fun publicInstance(method: Method): Method = method.also {
        check(Modifier.isPublic(it.modifiers) && !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers)) {
            "signature_mismatch：${it.declaringClass.name}#${it.name}"
        }
    }

    internal class Prepared(
        private val permission: Method?,
        private val register: Method,
        val receiverFlags: Int?,
        private val unregister: Method,
    ) {
        val hasPermissionQuery get() = permission != null
        fun checkPermission(alarms: Any) {
            permission?.let { check(invoke(it, alarms) == true) { "系统环境未允许准确闹钟" } }
        }
        fun registerClock(context: Any, receiver: Any, filter: Any, handler: Any) {
            if (receiverFlags == null) invoke(register, context, receiver, filter, null, handler)
            else invoke(register, context, receiver, filter, null, handler, receiverFlags)
        }
        fun unregisterClock(context: Any, receiver: Any) { invoke(unregister, context, receiver) }
    }

    private fun invoke(method: Method, receiver: Any, vararg arguments: Any?): Any? =
        try { method.invoke(receiver, *arguments) }
        catch (error: InvocationTargetException) { throw error.targetException }
}
