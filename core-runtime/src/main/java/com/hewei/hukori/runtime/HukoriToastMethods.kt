package com.hewei.hukori.runtime

import java.lang.reflect.Method

/** Only the plain system-rendered text contracts are candidates; no app identity is substituted. */
internal class HukoriToastMethods private constructor(private val target:Any,private val method:Method,private val ui:Boolean) {
    val requiresUiContext get()=ui
    fun submit(pkg:String,token:Any,text:CharSequence,duration:Int,isUiContext:Boolean,display:Int) {
        val result=if(ui)HukoriMethodContracts.invoke(method,target,pkg,token,text,duration,isUiContext,display,null)
            else HukoriMethodContracts.invoke(method,target,pkg,token,text,duration,display,null)
        if(method.returnType==java.lang.Boolean.TYPE)check(result==true) {"系统拒绝了吐司请求"}
    }
    companion object {
        fun prepare(target:Any,owner:Class<*>,binder:Class<*>,callback:Class<*>):HukoriToastMethods? {
            require(owner.isInstance(target)) {"吐司接口对象类型不符"}
            val prefix=arrayOf(String::class.java,binder,CharSequence::class.java,Integer.TYPE)
            // Android 14 void and Android 15+ boolean share parameters, but not return contracts.
            for(result in arrayOf(java.lang.Boolean.TYPE,Void.TYPE)) {
                val method=HukoriMethodContracts.optional(owner,"enqueueTextToast",result,*prefix,java.lang.Boolean.TYPE,Integer.TYPE,callback)
                if(method!=null)return HukoriToastMethods(target,method,true)
            }
            return HukoriMethodContracts.optional(owner,"enqueueTextToast",Void.TYPE,*prefix,Integer.TYPE,callback)?.let {HukoriToastMethods(target,it,false)}
        }
    }
}

internal class HukoriToastPolicy private constructor(private val change:Method) {
    // AOSP Toast.CHANGE_TEXT_TOASTS_IN_THE_SYSTEM; live overrides are not cached as a result.
    fun systemText()=HukoriMethodContracts.invoke(change,null,147798919L)==true
    companion object {
        fun prepare(owner:Class<*>)=HukoriMethodContracts.optionalStatic(owner,"isChangeEnabled",java.lang.Boolean.TYPE,java.lang.Long.TYPE)?.let(::HukoriToastPolicy)
    }
}
