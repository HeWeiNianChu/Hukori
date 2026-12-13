package com.hewei.hukori.runtime

import com.hewei.hukori.files.*
import org.mozilla.javascript.*
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/** Scope association contains configuration only, never a live file/session from an earlier call. */
internal object RuntimeFileCalls {
    private val key=Any()
    private class Invocation(val manager:FileManager,val token:RunToken)
    private val active=ThreadLocal<Invocation>()
    fun associate(scope:ScriptableObject,manager:FileManager?) { if(manager!=null)scope.associateValue(key,manager) }
    fun <T> saved(scope:Scriptable,token:RunToken,block:()->T):T = enter(
        (ScriptableObject.getTopLevelScope(scope) as? ScriptableObject)?.getAssociatedValue(key) as? FileManager,token,block)
    fun <T> enter(manager:FileManager?,token:RunToken,block:()->T):T {
        if(manager==null)return block()
        val previous=active.get()
        if(previous!=null && previous.manager===manager && previous.token===token)return block()
        val cancellation=object:FileCancellation {
            override fun check()=token.check()
            override fun deadlineNanos()=token.deadlineNanos
            override fun onCancel(action:Runnable)=token.onCancellation { action.run() }
        }
        FileBridge(manager,cancellation).use { bridge ->
            val adapter=object:HukoriJavaIo.Adapter {
                override fun invoke(method:Method,target:Any?,args:Array<Any?>):Any?=bridge.invoke(method,target,args,HukoriJavaIo.UNHANDLED)
                override fun construct(constructor:Constructor<*>,args:Array<Any?>):Any?=bridge.construct(constructor,args,HukoriJavaIo.UNHANDLED)
            }
            active.set(Invocation(manager,token))
            try { HukoriJavaIo.enter(adapter).use { return block() } }
            finally { if(previous==null)active.remove()else active.set(previous) }
        }
    }
}
