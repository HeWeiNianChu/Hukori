package com.hewei.hukori.hook

import android.content.Context
import android.os.*
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.HukoriUserContext
import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.util.concurrent.atomic.AtomicBoolean

internal class SystemControlAccess(private val loader:ClassLoader) {
    private val serviceManager by lazy { type("android.os.ServiceManager").getMethod("getService",String::class.java) }
    @Volatile private var contexts:Pair<Context,HukoriUserContext>?=null
    fun type(name:String)=Class.forName(name,false,loader)
    fun context(base:Context,user:Int):Context {
        val resolver=contexts?.takeIf { it.first===base }?.second ?: HukoriUserContext(base).also { contexts=base to it }
        return resolver.forUser(user)
    }
    fun method(receiver:Any,owner:Class<*>,name:String,vararg args:Class<*>):MethodHandle =
        MethodHandles.lookup().unreflect(owner.getMethod(name,*args).apply { isAccessible=true }).bindTo(receiver)
    fun optional(receiver:Any,owner:Class<*>,name:String,vararg args:Class<*>):MethodHandle? =
        try { method(receiver,owner,name,*args) } catch(_:NoSuchMethodException) { null }
    fun service(name:String,iface:String):Service {
        val binder=serviceManager.invoke(null,name) as? IBinder ?: throw CapabilityUnavailable("系统服务尚未就绪：$name")
        val api=type("$iface\$Stub").getMethod("asInterface",IBinder::class.java).invoke(null,binder)
            ?: throw CapabilityUnavailable("系统接口不可用：$iface")
        return Service(binder,api,type(iface))
    }
    fun optionalService(name:String,iface:String):Service? = try { service(name,iface) }
        catch(_:ClassNotFoundException) { null } catch(_:NoSuchMethodException) { null }
    class Service(val binder:IBinder,val api:Any,val type:Class<*>) : AutoCloseable {
        private val alive=AtomicBoolean(true)
        private val recipient=IBinder.DeathRecipient { alive.set(false) }
        private val remote=binder !is Binder
        init { if(remote) binder.linkToDeath(recipient,0) }
        val valid get()=alive.get() && binder.isBinderAlive
        override fun close() { if(remote && alive.get())binder.unlinkToDeath(recipient,0);alive.set(false) }
    }
    companion object {
        fun fixed(call:MethodHandle,position:Int,vararg values:Any?):MethodHandle=MethodHandles.insertArguments(call,position,*values)
    }
}
