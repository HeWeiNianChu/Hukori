package com.hewei.hukori.hook

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.os.IBinder
import android.os.IInterface
import android.util.ArrayMap
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/** Borrowed LoadedApk records only. A local record can precede a failed server registration,
 * so its Binder must also be checked against AMS before readiness is returned. */
internal class HukoriDirectReceiverRegistration(type: (String) -> Class<*>) {
    private val loaded = type("android.app.LoadedApk")
    private val contextImpl = type("android.app.ContextImpl")
    private val dispatcher = type("android.app.LoadedApk\$ReceiverDispatcher")
    private fun field(owner: Class<*>, name: String, expected: Class<*>): Field = owner.getDeclaredField(name).apply {
        require(this.type == expected && !Modifier.isStatic(modifiers)) { "直接广播注册字段不匹配：$name" }
        isAccessible = true
    }
    private val packageInfo = field(contextImpl, "mPackageInfo", loaded)
    private val receivers = field(loaded, "mReceivers", ArrayMap::class.java)
    private val receiver = field(dispatcher, "mReceiver", BroadcastReceiver::class.java)
    private val ownerContext = field(dispatcher, "mContext", Context::class.java)
    private val binder = field(dispatcher, "mIIntentReceiver", type("android.content.IIntentReceiver\$Stub"))
    private val registered = field(dispatcher, "mRegistered", java.lang.Boolean.TYPE)
    private val forgotten = field(dispatcher, "mForgotten", java.lang.Boolean.TYPE)

    class Snapshot internal constructor(val token: IBinder, internal val context: Any, internal val dispatcher: Any)

    fun packageInfo(context: Context): Any {
        var base = context
        repeat(16) {
            if(contextImpl.isInstance(base)) return requireNotNull(packageInfo.get(base)).also { require(loaded.isInstance(it)) }
            base = (base as? ContextWrapper)?.baseContext ?: error("无法确认直接广播的应用加载记录")
        }
        error("直接广播 Context 包装超过预算")
    }

    fun find(packageInfo: Any, target: Any): Snapshot? {
        require(loaded.isInstance(packageInfo))
        val map = receivers.get(packageInfo) as ArrayMap<*, *>
        return synchronized(map) {
            require(map.size <= 1024) { "直接广播 Context 注册表超过预算" }
            var result: Snapshot? = null
            var count = 0
            for((context, value) in map) {
                val entries = value as? ArrayMap<*, *> ?: error("直接广播接收器表类型不匹配")
                count += entries.size
                require(count <= 1024) { "直接广播接收器表超过预算" }
                // Identity lookup: BroadcastReceiver subclasses need not preserve Object.equals.
                for((candidate, record) in entries) if(candidate === target) {
                    require(result == null && dispatcher.isInstance(record)) { "直接广播接收器归属不唯一" }
                    check(receiver.get(record) === target && ownerContext.get(record) === context)
                    check(registered.getBoolean(record) && !forgotten.getBoolean(record)) { "直接广播接收器正在注销" }
                    val token = (binder.get(record) as IInterface).asBinder()
                    result = Snapshot(token, requireNotNull(context), requireNotNull(record))
                }
            }
            result
        }
    }

    fun unchanged(packageInfo: Any, target: Any, snapshot: Snapshot): Boolean = find(packageInfo, target)?.let {
        it.token === snapshot.token && it.context === snapshot.context && it.dispatcher === snapshot.dispatcher
    } == true
}
