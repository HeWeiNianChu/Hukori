package com.hewei.hukori.hook

import android.os.*
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference

/** Uses the installed interface/transaction table and installed parcel creators. No copied
 * android.* classes, polling manager, or retained asynchronous connector request. */
internal class HukoriTetheringCallback(private val contract: Contract, event: (String, Any?) -> Unit) : AutoCloseable {
    constructor(api: Class<*>,type:(String)->Class<*>,event:(String,Any?)->Unit):this(Contract(api,type),event)
    private val event = AtomicReference<((String, Any?) -> Unit)?>(event)
    internal data class Entry(val method: Method, val creator: Parcelable.Creator<*>?)
    class Contract(val api:Class<*>, type:(String)->Class<*>) {
        val descriptor=api.name
        private val stub=type("$descriptor\$Stub")
        internal val calls:Map<Int,Entry> = api.declaredMethods.associate { method->
            require(method.returnType==Void.TYPE && method.parameterCount==1 && !java.lang.reflect.Modifier.isStatic(method.modifiers)) { "未核对的热点回调：$method" }
            val arg=method.parameterTypes.single()
            val expected=when(method.name) {
                "onResult","onCallbackStopped","onOffloadStatusChanged"->Integer.TYPE
                "onSupportedTetheringTypes"->java.lang.Long.TYPE
                "onCallbackStarted"->type("android.net.TetheringCallbackStartedParcel")
                "onConfigurationChanged"->type("android.net.TetheringConfigurationParcel")
                "onTetherStatesChanged"->type("android.net.TetherStatesParcel")
                "onUpstreamChanged"->type("android.net.Network")
                "onTetherClientsChanged"->List::class.java
                else->throw NoSuchMethodException("未核对的热点回调：$method")
            }
            require(arg==expected) { "热点回调参数不匹配：$method" }
            val relevant=method.name in setOf("onCallbackStarted","onConfigurationChanged","onTetherStatesChanged")
            val creator=if(relevant)arg.getField("CREATOR").get(null) as Parcelable.Creator<*> else null
            val transaction=stub.getDeclaredField("TRANSACTION_${method.name}").apply { isAccessible=true }
            require(transaction.type==Integer.TYPE && java.lang.reflect.Modifier.isStatic(transaction.modifiers))
            val code=transaction.getInt(null);require(code in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION)
            code to Entry(method,creator)
        }.also { require(it.size==api.declaredMethods.size) { "热点回调事务号不唯一" } }
        init {
            require(api.isInterface && IInterface::class.java.isAssignableFrom(api))
            val names=calls.values.map { it.method.name }.toSet()
            require(if(names.contains("onResult"))names==setOf("onResult") else
                names.containsAll(setOf("onCallbackStarted","onCallbackStopped","onConfigurationChanged","onTetherStatesChanged")))
        }
    }
    val binder: Binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if(code == INTERFACE_TRANSACTION) { reply?.writeString(contract.descriptor); return true }
            val entry = contract.calls[code] ?: return super.onTransact(code, data, reply, flags)
            data.enforceInterface(contract.descriptor)
            if(this@HukoriTetheringCallback.event.get() == null) return true
            try {
                require(data.dataAvail()<=262144) { "热点回调超出预算" }
                val value = when(entry.method.name) {
                    "onResult", "onCallbackStopped" -> data.readInt()
                    "onCallbackStarted", "onConfigurationChanged", "onTetherStatesChanged" ->
                        if(data.readInt() == 0) null else entry.creator!!.createFromParcel(data)
                    else -> return true // Unused one-way payload; avoid allocating client lists.
                }
                dispatch(entry.method.name, value)
            } catch(t: Throwable) { dispatch("failure", t) }
            return true
        }
    }
    val proxy: Any = Proxy.newProxyInstance(contract.api.classLoader, arrayOf(contract.api)) { instance, method, args -> when(method.name) {
        "asBinder" -> binder
        "hashCode" -> System.identityHashCode(instance)
        "equals" -> instance === args?.firstOrNull()
        "toString" -> "HukoriTetheringCallback"
        else -> { dispatch(method.name, args?.firstOrNull()); null }
    } }
    init { binder.attachInterface(proxy as IInterface, contract.descriptor) }
    private fun dispatch(name: String, value: Any?) {
        val callback = event.get() ?: return
        try { callback(name, value) } catch(t: Throwable) {
            if(name != "failure") runCatching { event.get()?.invoke("failure", t) }
        }
    }
    override fun close() { event.set(null) }
}
