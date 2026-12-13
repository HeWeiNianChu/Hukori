package com.hewei.hukori.hook

import android.net.Uri
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.runtime.*

/** Global Zen only. App interruption-filter rules are not equivalent on recent platforms. */
internal class HukoriDndMethods(private val target:HukoriCallTarget,private val uri:Class<*>) {
    val read by lazy {ControlCalls(target.required("getZenMode",Integer.TYPE),Integer.TYPE)}
    val write by lazy {
        val modern=target.optional("setZenMode",Void.TYPE,Integer.TYPE,uri,String::class.java,java.lang.Boolean.TYPE)
        val call=if(modern!=null)SystemControlAccess.fixed(modern,1,null,"Hukori:automation",false)
            else SystemControlAccess.fixed(target.required("setZenMode",Void.TYPE,Integer.TYPE,uri,String::class.java),1,null,"Hukori:automation")
        ControlCalls(call,Void.TYPE,Integer.TYPE)
    }
}

/** Getter and setter were already independent; now return contracts are also checked before use. */
internal class DndControls(private val methods:HukoriDndMethods,private val isValid:()->Boolean={true},private val dispose:()->Unit={}) : SystemControlBinding {
    constructor(service:SystemControlAccess.Service):this(HukoriDndMethods(HukoriCallTarget(service.api,service.type),Uri::class.java),{service.valid},{service.close()})
    override val valid get()=isValid()
    private fun mode(value:String)=when(value) {"OFF"->0;"PRIORITY"->1;"NONE"->2;"ALARMS"->3;else->error("未知勿扰模式")}
    override fun read(plan:SystemControlPlan,token:RunToken):Any {
        token.check()
        return methods.read.integer().also {if(it !in 0..3)throw CapabilityUnavailable("勿扰模式未知")}
    }
    override fun matches(plan:SystemControlPlan,value:Any)=value==mode(plan.text("mode"))
    override fun execute(plan:SystemControlPlan,token:RunToken):Any {
        token.check()
        val write=methods.write
        val target=if(plan.text("mode")=="TOGGLE")if(read(plan,token)==0)mode(plan.text("toggleMode","PRIORITY")) else 0 else mode(plan.text("mode"))
        token.check();write.integer(target)
        return mapOf("status" to "SUBMITTED","mode" to target)
    }
    override fun close()=dispose()
}
