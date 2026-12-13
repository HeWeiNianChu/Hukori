package com.hewei.hukori.hook

import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.util.ArrayMap
import android.util.ArraySet
import android.util.SparseArray
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.runtime.HukoriMethodContracts
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/** Reads only existing SystemUI registrations. AbstractReceiver's flag alone also includes
 * registrations merely queued to BroadcastDispatcher, so inspect on its actual owner looper. */
internal class HukoriFloatingRegistration(type: (String) -> Class<*>) {
    companion object {
        const val DISPATCHER = "com.android.systemui.broadcast.BroadcastDispatcher"
        const val USER = "com.android.systemui.broadcast.UserBroadcastDispatcher"
        const val ACTION = "com.android.systemui.broadcast.ActionReceiver"
        const val DATA = "com.android.systemui.broadcast.ReceiverData"
    }
    private val dependency = type("com.android.systemui.Dependency")
    private val dispatcher = type(DISPATCHER)
    private val user = type(USER)
    private val action = type(ACTION)
    private val data = type(DATA)
    private val handler = type("$DISPATCHER\$handler\$1")
    private val removal = type("com.android.systemui.broadcast.PendingRemovalStore")
    private val pending = type("android.util.SparseSetArray")
    private fun field(owner: Class<*>, name: String, expected: Class<*>, static: Boolean = false): Field =
        owner.getDeclaredField(name).apply {
            require(this.type == expected && Modifier.isStatic(modifiers) == static) { "浮窗注册字段契约不匹配：$name" }
            isAccessible = true
        }
    private val singleton = field(dependency, "sDependency", dependency, true)
    private val dependencies = field(dependency, "mDependencies", ArrayMap::class.java)
    private val dispatchHandler = field(dispatcher, "handler", handler)
    private val handlerOwner = field(handler, "this\$0", dispatcher)
    private val receivers = field(dispatcher, "receiversByUser", SparseArray::class.java)
    private val pendingStore = field(dispatcher, "removalPendingStore", removal)
    private val removals = field(removal, "pendingRemoval", pending)
    private val contains = HukoriMethodContracts.optional(pending, "contains", java.lang.Boolean.TYPE, Integer.TYPE, Any::class.java)
        ?: throw NoSuchMethodException("SparseSetArray.contains contract")
    private val userId = field(user, "userId", Integer.TYPE)
    private val workerLooper = field(user, "workerLooper", Looper::class.java)
    private val actions = field(user, "actionsToActionsReceivers", ArrayMap::class.java)
    private val actionName = field(action, "action", String::class.java)
    private val actionUser = field(action, "userId", Integer.TYPE)
    private val registered = field(action, "registered", java.lang.Boolean.TYPE)
    private val records = field(action, "receiverDatas", ArraySet::class.java)
    private val target = field(data, "receiver", BroadcastReceiver::class.java)
    private val filter = field(data, "filter", IntentFilter::class.java)

    init { require(Handler::class.java.isAssignableFrom(handler) && BroadcastReceiver::class.java.isAssignableFrom(action)) }

    private fun existing(): Any {
        val owner = singleton.get(null) ?: error("SystemUI 依赖尚未初始化")
        return synchronized(owner) {
            (dependencies.get(owner) as ArrayMap<*, *>)[dispatcher]
                ?.also { require(dispatcher.isInstance(it)) } ?: error("SystemUI 广播分发器尚未初始化")
        }
    }
    fun ready(receiver: Any, selectedUser: Int, gate: GenerationGate) {
        val owner = existing()
        val thread = dispatchHandler.get(owner) as Handler
        require(handlerOwner.get(thread) === owner) { "浮窗广播线程归属不匹配" }
        val read = {
            require(Looper.myLooper() === thread.looper)
            val byUser = receivers.get(owner) as SparseArray<*>
            val pending = removals.get(pendingStore.get(owner))
            val removing = synchronized(pending) {
                HukoriMethodContracts.invoke(contains, pending, selectedUser, receiver) == true ||
                    HukoriMethodContracts.invoke(contains, pending, -1, receiver) == true
            }
            check(!removing) { "浮窗接收器正在注销" }
            check(listOf(selectedUser, -1).any { id ->
                val bucket = byUser.get(id) ?: return@any false
                require(user.isInstance(bucket) && userId.getInt(bucket) == id && workerLooper.get(bucket) === thread.looper)
                val entries = actions.get(bucket) as ArrayMap<*, *>
                require(entries.size <= 1024) { "广播注册表超过核对预算" }
                entries.values.any { entry ->
                    require(action.isInstance(entry))
                    if(actionName.get(entry) != HukoriFloatingReply.ACTION || actionUser.getInt(entry) != id || !registered.getBoolean(entry)) false
                    else {
                        val listeners = records.get(entry) as ArraySet<*>
                        require(listeners.size <= 1024) { "广播接收器超过核对预算" }
                        listeners.any { value ->
                            require(data.isInstance(value))
                            target.get(value) === receiver && (filter.get(value) as IntentFilter).hasAction(HukoriFloatingReply.ACTION)
                        }
                    }
                }
            }) { "浮窗广播接收器尚未完成注册" }
        }
        if(Looper.myLooper() === thread.looper) gate.withLease(read)
        else HukoriReadinessDispatch.read(gate, thread::post, thread::removeCallbacks, 1500, read)
        check(existing() === owner) { "SystemUI 广播分发器已变化" }
    }
}
