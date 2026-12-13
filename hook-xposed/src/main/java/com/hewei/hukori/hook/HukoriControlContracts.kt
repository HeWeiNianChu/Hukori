package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.HukoriMethodContracts
import java.lang.invoke.MethodHandle

/** A borrowed receiver; its enclosing binding owns any Binder death registration. */
internal data class HukoriCallTarget(val receiver:Any,val type:Class<*>) {
    fun optional(name:String,result:Class<*>,vararg parameters:Class<*>):MethodHandle? =
        HukoriMethodContracts.optional(type,name,result,*parameters)?.let { HukoriMethodContracts.bind(receiver,it) }
    fun required(name:String,result:Class<*>,vararg parameters:Class<*>) = optional(name,result,*parameters)
        ?: throw CapabilityUnavailable("没有已核对的接口：${type.name}#$name")
}

/** Lazily binds one operation at a time. No real read or write is used as a feature probe. */
internal class HukoriAudioMethods(private val direct:()->HukoriCallTarget?,private val manager:()->HukoriCallTarget,
    private val packageName:String,private val attribution:()->String?,private val retainManager:(String)->Boolean={false}) {
    private val int=Integer.TYPE
    private fun read(name:String,result:Class<*>,stream:Boolean=true):ControlCalls {
        val args=if(stream)arrayOf(int) else emptyArray()
        val call=if(retainManager(name))manager().required(name,result,*args)
            else direct()?.optional(name,result,*args) ?: manager().required(name,result,*args)
        return ControlCalls(call,result,*args)
    }
    val current by lazy { read("getStreamVolume",int) }
    val maximum by lazy { read("getStreamMaxVolume",int) }
    // Old platforms without either minimum contract retain the documented legacy zero floor.
    val minimum by lazy {
        (if(retainManager("getStreamMinVolume"))manager().required("getStreamMinVolume",int,int)
            else direct()?.optional("getStreamMinVolume",int,int) ?: manager().optional("getStreamMinVolume",int,int))?.let { ControlCalls(it,int,int) }
    }
    val muted by lazy { read("isStreamMute",java.lang.Boolean.TYPE) }
    val ringer by lazy {
        ControlCalls(direct()?.optional("getRingerModeExternal",int) ?: manager().required("getRingerMode",int),int)
    }
    private fun write(name:String):ControlCalls {
        if(retainManager(name))return ControlCalls(manager().required(name,Void.TYPE,int,int,int),Void.TYPE,int,int,int)
        val api=direct()
        val attributed=api?.optional(name+"WithAttribution",Void.TYPE,int,int,int,String::class.java,String::class.java)
        val selected=if(attributed!=null) SystemControlAccess.fixed(attributed,3,packageName,attribution()) else {
            val legacy=api?.optional(name,Void.TYPE,int,int,int,String::class.java)
            if(legacy!=null)SystemControlAccess.fixed(legacy,3,packageName) else manager().required(name,Void.TYPE,int,int,int)
        }
        return ControlCalls(selected,Void.TYPE,int,int,int)
    }
    val set by lazy { write("setStreamVolume") }
    val adjust by lazy { write("adjustStreamVolume") }
    // AudioManager owns policy-dependent routing through MediaSessionLegacyHelper on some OSes.
    val followSystem by lazy { ControlCalls(manager().required("adjustVolume",Void.TYPE,int,int),Void.TYPE,int,int) }
    val setRinger by lazy {
        val api=if(retainManager("setRingerMode"))null else direct()
        val set=api?.optional("setRingerModeExternal",Void.TYPE,int,String::class.java)
        val valid=api?.optional("isValidRingerMode",java.lang.Boolean.TYPE,int)
        if(set!=null && valid!=null) {
            val check=ControlCalls(valid,java.lang.Boolean.TYPE,int)
            val call=ControlCalls(SystemControlAccess.fixed(set,1,packageName),Void.TYPE,int)
            val write:(Int)->Unit = { mode -> if(check.truth(mode))call.integer(mode) }
            write
        } else {
            val call=ControlCalls(manager().required("setRingerMode",Void.TYPE,int),Void.TYPE,int)
            val write:(Int)->Unit = { mode -> call.integer(mode) }
            write
        }
    }
}

/** Sample-confirmed manager semantics that a raw Binder call would bypass. No SDK/ROM gate. */
internal class HukoriAudioPolicy(type:Class<*>) {
    private val vendor=hasField(type,"mAmExt")
    private val currentCached=hasField(type,"mVolCache")
    private val minimumCached=hasField(type,"mVolMinCache")
    private val maximumCached=hasField(type,"mVolMaxCache")
    fun retainManager(operation:String)=when(operation) {
        "setStreamVolume","adjustStreamVolume","setRingerMode"->vendor
        "getStreamVolume"->vendor || currentCached
        "getStreamMinVolume"->vendor || minimumCached
        "getStreamMaxVolume"->vendor || maximumCached
        else->false
    }
    companion object {
        private fun hasField(type:Class<*>,name:String):Boolean {
            var owner:Class<*>?=type
            while(owner!=null) {
                try {owner.getDeclaredField(name);return true}
                catch(_:NoSuchFieldException) {owner=owner.superclass}
            }
            return false
        }
    }
}

/** Display read/write selection is independent, including manager-only and Settings-only layouts. */
internal class HukoriBrightnessMethods(private val direct:()->HukoriCallTarget?,private val manager:()->HukoriCallTarget?,
    private val displayId:Int) {
    private val int=Integer.TYPE
    private val float=java.lang.Float.TYPE
    val read by lazy {
        (direct()?.optional("getBrightness",float,int) ?: manager()?.optional("getBrightness",float,int))?.let {
            ControlCalls(SystemControlAccess.fixed(it,0,displayId),float)
        }
    }
    val write by lazy {
        (direct()?.optional("setBrightness",Void.TYPE,int,float) ?: manager()?.optional("setBrightness",Void.TYPE,int,float))?.let {
            ControlCalls(SystemControlAccess.fixed(it,0,displayId),Void.TYPE,float)
        }
    }
}
