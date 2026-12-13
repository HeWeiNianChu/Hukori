package com.hewei.hukori.runtime

import java.lang.reflect.Method

/** ART can copy one interface default method into several concrete classes.
 * Method.equals considers those copies equal, although they need separate hooks. */
class HookMethodKey private constructor(val method:Method,private val dispatchId:Long) {
    companion object {
        fun of(method:Method)=HookMethodKey(method,
            if(method.isDefault && AndroidVirtualMethod.isAndroid)AndroidVirtualMethod.identity(method) else 0L)
    }
    val installationId:String get()=if(dispatchId!=0L)"virtual:$dispatchId" else method.toGenericString()
    override fun hashCode():Int=if(dispatchId!=0L)dispatchId.hashCode() else method.hashCode()
    override fun equals(other:Any?):Boolean=other is HookMethodKey &&
        if(dispatchId!=0L || other.dispatchId!=0L)dispatchId==other.dispatchId else method==other.method
    override fun toString():String="${method.toGenericString()}@$installationId"
}

/** Standard JNI only: no ART layout access, hooking runtime, or class enumeration. */
internal object AndroidVirtualMethod {
    val isAndroid=System.getProperty("java.vm.name")=="Dalvik"
    private object Native {
        external fun resolve(type:Class<*>,name:String,descriptor:String):Method
        external fun identity(method:Method):Long
    }
    fun resolve(type:Class<*>,method:Method):Method {
        if(!method.isDefault)return method
        check(!type.isInterface){"interface_default_requires_concrete_target：接口默认方法需要指定实际实现类"}
        if(!isAndroid)return method
        HukoriNativeMethodLibrary.load()
        return Native.resolve(type,method.name,descriptor(method)).also{
            // Some ART debugging modes canonicalize copied default methods through indirect
            // JNI IDs. Hooking that shared interface Method would silently miss dispatch.
            check(identity(it)!=identity(method)){"interface_default_dispatch_unavailable：当前运行环境无法取得接口默认方法的独立入口，请使用非调试目标或显式重写的方法"}
            check(it.name==method.name&&it.parameterTypes.contentEquals(method.parameterTypes)&&it.returnType==method.returnType){"virtual_method_signature_mismatch"}
        }
    }
    fun identity(method:Method):Long {
        HukoriNativeMethodLibrary.load()
        return Native.identity(method).also{check(it!=0L){"virtual_method_identity_missing"}}
    }
    internal fun descriptor(method:Method):String=method.parameterTypes.joinToString("",prefix="(",postfix=")"){descriptor(it)}+descriptor(method.returnType)
    private fun descriptor(type:Class<*>):String=when(type) {
        java.lang.Void.TYPE->"V";java.lang.Boolean.TYPE->"Z";java.lang.Byte.TYPE->"B";java.lang.Character.TYPE->"C"
        java.lang.Short.TYPE->"S";java.lang.Integer.TYPE->"I";java.lang.Long.TYPE->"J";java.lang.Float.TYPE->"F";java.lang.Double.TYPE->"D"
        else->if(type.isArray)type.name.replace('.','/') else "L${type.name.replace('.','/')};"
    }
}
