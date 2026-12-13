package com.hewei.hukori.hook

import com.hewei.hukori.runtime.HukoriMethodContracts
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** Complete, side-effect-free preparation for stable framework notification variants. */
internal object HukoriNotificationContracts {
    class Record(private val getter: Method?, private val field: Field?) {
        fun read(value: Any): Any? = if(getter!=null) HukoriMethodContracts.invoke(getter, value) else field!!.get(value)
    }
    fun record(type: Class<*>, notification: Class<*>): Record {
        val getter = HukoriMethodContracts.optional(type, "getSbn", notification)
        if(getter != null) return Record(getter, null)
        val field = type.getDeclaredField("sbn")
        if(field.type != notification || Modifier.isStatic(field.modifiers)) throw NoSuchFieldException("NotificationRecord.sbn contract")
        return Record(null, field.apply { isAccessible = true })
    }
    data class Cancel(val method: Method, val opPackage: Boolean) {
        fun arguments(pkg: String, op: String, tag: String?, id: Int, user: Int): Array<Any?> =
            if(opPackage) arrayOf(pkg, op, tag, id, user) else arrayOf(pkg, tag, id, user)
    }
    fun cancel(api: Class<*>): Cancel {
        val s = String::class.java; val i = Integer.TYPE
        HukoriMethodContracts.optional(api, "cancelNotificationWithTag", Void.TYPE, s, s, s, i, i)?.let { return Cancel(it, true) }
        val legacy = HukoriMethodContracts.optional(api, "cancelNotificationWithTag", Void.TYPE, s, s, i, i)
            ?: throw NoSuchMethodException("cancelNotificationWithTag contract")
        return Cancel(legacy, false)
    }
}
