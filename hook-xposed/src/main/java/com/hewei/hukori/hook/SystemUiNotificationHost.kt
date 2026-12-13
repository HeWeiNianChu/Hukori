package com.hewei.hukori.hook

import android.content.*
import android.os.*
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import com.hewei.hukori.ui.icons.NotificationIcons
import java.util.concurrent.*

internal class SystemUiNotificationHost(private val context:Context,private val generationGate:GenerationGate,private val backend:()->IHukoriRuntime?):IHukoriNotificationHost.Stub(),AutoCloseable {
    private val closed=java.util.concurrent.atomic.AtomicBoolean()
    private val access=SystemControlAccess(context.classLoader)
    private val floatingReply by lazy { HukoriFloatingReply(context,generationGate) }
    private data class UserHost(val context:Context,val host:NativeNotificationHost,val receiver:BroadcastReceiver)
    private val hosts=ConcurrentHashMap<Int,UserHost>()
    private fun host(user:Int):NativeNotificationHost {
        check(!closed.get()) { "SystemUI 通知宿主已关闭" }
        hosts[user]?.let { return it.host }
        require(user>=0 && hosts.size<8) { "通知用户宿主达到上限" }
        val scoped=access.context(context,user)
        val value=NativeNotificationHost(scoped,NotificationPublisher.SYSTEM_UI,{ id,small->
            if(id.startsWith("content:")) {
                val bytes=scoped.contentResolver.call(android.net.Uri.parse("content://${Wire.AUTHORITY}"),Protocol.NOTIFICATION_ICON,null,
                    Bundle().apply { putString("uri",id);putBoolean("small",small) })?.getByteArray("png") ?: error("通知图片不可用")
                require(bytes.size<=524288);android.graphics.drawable.Icon.createWithData(bytes,0,bytes.size)
            } else NotificationIcons.resolve(scoped,id,small)
        },hostUser=user)
        // Only the runtime notification lane calls this endpoint. Reuse one receiver per user.
        val receiver=receiver()
        register(scoped,receiver)
        val candidate=UserHost(scoped,value,receiver)
        val old=hosts.putIfAbsent(user,candidate)
        if(old!=null)scoped.unregisterReceiver(receiver)
        return old?.host ?: value
    }
    private val worker=ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,ArrayBlockingQueue<Runnable>(32),{r->Thread(r,"HukoriNotificationClicks").apply { isDaemon=true }},ThreadPoolExecutor.AbortPolicy())
    private fun receiver()=object:BroadcastReceiver() {
        override fun onReceive(context:Context,intent:Intent) {
            if(closed.get())return
            val pending=goAsync()
            try { dispatchNotificationCallback(generationGate,worker,{ pending.finish() }) {
                try { val e=NativeNotificationHost.event(intent);backend()?.notificationCallback(e[0],e[1],e[2],e[3]) }
                catch(t:Exception) { android.util.Log.e("HukoriNotifications","Notification callback rejected",t) }
            } } catch(_:RejectedExecutionException) { /* The dispatcher has already finished the broadcast and released its lease. */ }
            catch(t:Exception) { android.util.Log.e("HukoriNotifications","Notification callback dispatch failed",t) }
        }
    }
    private fun register(scoped:Context,receiver:BroadcastReceiver) {
        val filter=IntentFilter(NativeNotificationHost.ACTION).apply { addDataScheme("hukori-notification") }
        if(Build.VERSION.SDK_INT>=33)scoped.registerReceiver(receiver,filter,Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("DEPRECATION") scoped.registerReceiver(receiver,filter,"android.permission.STATUS_BAR_SERVICE",null,Context.RECEIVER_NOT_EXPORTED)
    }
    override fun exchange(userId:Int,request:String,gate:IBinder):String = generationGate.withLease {
        check(Binder.getCallingUid()==Process.SYSTEM_UID)
        // Private endpoint is handed only to the authenticated runtime; UID survives Binder dispatch.
        require(request.toByteArray().size<=NotificationSpecs.MAX_BYTES)
        val decoded=Wire.json.decodeFromString<NotificationHostRequest>(request)
        val identity=Binder.clearCallingIdentity()
        val checkRequest:()->Unit = {
            val input=Parcel.obtain();val output=Parcel.obtain()
            try { check(gate.transact(Protocol.TOAST_CHECK,input,output,0));output.readException();check(output.readInt()==1) { "通知请求已取消或过期" } }
            finally { input.recycle();output.recycle() }
        }
        try {
            check(!closed.get()) { "SystemUI 通知宿主已关闭" }
            val reply=if(decoded.operation==HukoriFloatingReply.OPERATION)floatingReply.readiness(userId,checkRequest) { receiver ->
                val input=Parcel.obtain();val output=Parcel.obtain()
                try {
                    input.writeStrongBinder(receiver)
                    check(gate.transact(HukoriFloatingReply.DIRECT_REGISTRATION_CHECK,input,output,0)) { "系统端未提供直接广播注册核验" }
                    output.readException()
                    check(output.readInt()==1) { output.readString() ?: "系统端未确认直接广播注册" }
                } finally { input.recycle();output.recycle() }
            }
                else host(userId).exchange(userId,decoded,checkRequest)
            Wire.json.encodeToString(reply)
        } finally { Binder.restoreCallingIdentity(identity) }
    }
    override fun close() {
        // The owning module pauses this shared gate before retirement. Keep handles if work is still using them.
        check(!generationGate.accepting && generationGate.active==0L) { "SystemUI 通知宿主仍有在途操作" }
        closed.set(true)
        var failure:Throwable?=null
        hosts.entries.forEach { (user,host)->
            try { host.context.unregisterReceiver(host.receiver);hosts.remove(user,host) }
            catch(t:Throwable) { if(failure==null)failure=t else failure!!.addSuppressed(t) }
        }
        worker.shutdown()
        // Keep failed registrations owned; module shutdown retains this host if close fails.
        failure?.let { throw it }
    }
}
