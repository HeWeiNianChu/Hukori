package com.hewei.hukori.hook

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import java.lang.reflect.Modifier

/** The export flag is a platform contract, not an Android version allowlist. */
internal object PlatformReceiverRegistration {
    private val exported: Int? by lazy {
        val field = try { Context::class.java.getField("RECEIVER_EXPORTED") } catch (_: NoSuchFieldException) { null }
        field?.let {
            check(it.type == Int::class.javaPrimitiveType && Modifier.isStatic(it.modifiers)) { "广播导出标志类型不符" }
            it.getInt(null)
        }
    }
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun register(context: Context, receiver: BroadcastReceiver, filter: IntentFilter, permission: String?, handler: Handler?): Intent? {
        val flag = exported
        return if (flag == null) context.registerReceiver(receiver, filter, permission, handler)
            else context.registerReceiver(receiver, filter, permission, handler, flag)
    }
}
