package com.hewei.hukori.hook

import com.hewei.hukori.runtime.HukoriMethodContracts
import java.lang.invoke.MethodHandles

/** The local legacy overload's ints are (displayId, mode), unlike the Binder overload. */
internal object HukoriInputContracts {
    /** Binder maps both dispatcher rejection and timeout to false; a DOWN may still be owned. */
    fun chordAcknowledgement(accepted: Boolean): Boolean {
        check(accepted) { "组合键注入返回 false（可能拒绝或超时），结果未知；保留松键清理且不重放" }
        return true
    }
    fun prepare(target:HukoriCallTarget?,event:Class<*>,display:Int,local:()->HukoriCallTarget?,manager:()->HukoriCallTarget?,mode:Int=2):HukoriInputCalls? {
        require(mode==1 || mode==2)
        val setter=HukoriMethodContracts.inherited(event,"setDisplayId",Void.TYPE,Integer.TYPE)?.let {MethodHandles.lookup().unreflect(it)}
        val direct=target?.optional("injectInputEvent",java.lang.Boolean.TYPE,event,Integer.TYPE)
        if(setter!=null && direct!=null)return HukoriInputCalls(SystemControlAccess.fixed(direct,1,mode),setter,false,display)
        if(setter==null) {
            val legacy=local()?.optional("injectInputEvent",java.lang.Boolean.TYPE,event,Integer.TYPE,Integer.TYPE)
            if(legacy!=null)return HukoriInputCalls(SystemControlAccess.fixed(legacy,2,mode),null,true,display)
            if(display!=0)return null // Default-only APIs cannot claim another display was targeted.
            if(direct!=null)return HukoriInputCalls(SystemControlAccess.fixed(direct,1,mode),null,false,display)
        }
        val fallback=manager()?.optional("injectInputEvent",java.lang.Boolean.TYPE,event,Integer.TYPE) ?: return null
        return HukoriInputCalls(SystemControlAccess.fixed(fallback,1,mode),setter,false,display)
    }
}
