package com.hewei.hukori.runtime

import android.content.Context
import android.os.*
import android.widget.Toast

/** Engine-owned preparation, borrowed notification service; no extra listener or retained toast. */
internal class HukoriSystemToast {
    private data class Binding(val binder:IBinder,val methods:HukoriToastMethods?)
    private var binding:Binding?=null // Used only on the host's UI thread.
    private val owner by lazy {Class.forName("android.app.INotificationManager")}
    private val callback by lazy {Class.forName("android.app.ITransientNotificationCallback")}
    private val display by lazy {HukoriMethodContracts.optional(Context::class.java,"getDisplayId",Integer.TYPE)}
    private val ui by lazy {HukoriMethodContracts.optional(Context::class.java,"isUiContext",java.lang.Boolean.TYPE)}
    private val policy by lazy {
        try {HukoriToastPolicy.prepare(Class.forName("android.compat.Compatibility"))}
        catch(_:ClassNotFoundException) {null}
    }
    private var noTextContract=false

    fun show(context:Context,message:String,duration:Int,check:()->Unit) {
        // The platform's per-process compatibility override also applies to system text toasts.
        // A matching enqueue signature alone must not switch a legacy/custom-rendered Toast.
        val selected=if(noTextContract || policy?.systemText()!=true)null else prepare()
        val methods=selected?.methods
        if(methods==null || display==null || methods.requiresUiContext && ui==null) {
            check();Toast.makeText(context,message,duration).show();return
        }
        val id=HukoriMethodContracts.invoke(requireNotNull(display),context) as Int
        val isUi=ui?.let {HukoriMethodContracts.invoke(it,context) as Boolean} ?: false
        val token=Binder()
        check()
        // NMS retains a successfully submitted token until the platform toast lifecycle finishes.
        // An exception/false is never retried, and cancelling the action does not retract a toast.
        methods.submit(context.opPackageName,token,message,duration,isUi,id)
    }
    private fun prepare():Binding? {
        binding?.takeIf {it.binder.isBinderAlive}?.let {return it}
        binding=null
        val callbackType=try {callback} catch(_:ClassNotFoundException) {noTextContract=true;return null}
        val service=Class.forName("android.os.ServiceManager").getMethod("getService",String::class.java).invoke(null,"notification") as? IBinder
            ?: throw CapabilityUnavailable("通知服务尚未就绪")
        val api=Class.forName("android.app.INotificationManager\$Stub").getMethod("asInterface",IBinder::class.java).invoke(null,service)
            ?: throw CapabilityUnavailable("通知接口不可用")
        val methods=HukoriToastMethods.prepare(api,owner,IBinder::class.java,callbackType)
        if(methods==null)noTextContract=true
        return Binding(service,methods).also {binding=it}
    }
}
