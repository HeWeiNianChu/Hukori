package com.hewei.hukori.data

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import com.hewei.hukori.MainActivity
import com.hewei.hukori.R
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.ipc.IHukoriRuntime
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.NativeNotificationHost
import com.hewei.hukori.ui.icons.NotificationIcons
import java.util.concurrent.*

/** BridgeProvider authenticates SYSTEM_UID; attribution and notification permission stay with Hukori. */
internal object AppNotificationBridge {
    private val worker=ThreadPoolExecutor(0,1,10,TimeUnit.SECONDS,ArrayBlockingQueue<Runnable>(32),{r->Thread(r,"HukoriNotificationCallbacks").apply { isDaemon=true }},ThreadPoolExecutor.AbortPolicy())
    private var native:NativeNotificationHost?=null
    fun dispatch(work:()->Unit,rejected:()->Unit={}) { try { worker.execute(work) } catch(_:RejectedExecutionException) { rejected() } }
    /** Called on the connection initializer's worker; completion means Binder accepted readiness. */
    fun ready(runtime:IHukoriRuntime) {
        if(runtime.protocolVersion>=NotificationSpecs.MIN_RUNTIME_VERSION)runtime.notificationAppReady()
    }
    fun native(context:Context,request:Bundle):Bundle {
        require(request.getInt("userId",-1)==Process.myUid()/100000)
        val text=requireNotNull(request.getString("request"));require(text.toByteArray().size<=NotificationSpecs.MAX_BYTES)
        val spec=Wire.json.decodeFromString<NotificationHostRequest>(text)
        val gate=requireNotNull(request.getBinder("gate"))
        val host=synchronized(this) { native ?: NativeNotificationHost(context.applicationContext,NotificationPublisher.APP,{ id,small->
            if(id.isEmpty() && small)android.graphics.drawable.Icon.createWithResource(context,R.drawable.ic_hukori_mark) else NotificationIcons.resolve(context,id,small)
        },android.content.ComponentName(context,NotificationActionReceiver::class.java)).also { native=it } }
        val identity=Binder.clearCallingIdentity()
        try { return Bundle().apply { putString("reply",Wire.json.encodeToString(host.exchange(Process.myUid()/100000,spec) {
            val input=Parcel.obtain();val output=Parcel.obtain()
            try { check(gate.transact(Protocol.TOAST_CHECK,input,output,0));output.readException();check(output.readInt()==1) { "通知请求已取消或过期" } }
            finally { input.recycle();output.recycle() }
        })) } } finally { Binder.restoreCallingIdentity(identity) }
    }

    fun image(context:Context,uri:String,small:Boolean):Bundle {
        val drawable=requireNotNull(NotificationIcons.resolve(context,uri,small)?.loadDrawable(context))
        val size=if(small)96 else 512
        val bitmap=android.graphics.Bitmap.createBitmap(size,size,android.graphics.Bitmap.Config.ARGB_8888)
        try {
            drawable.setBounds(0,0,size,size);drawable.draw(android.graphics.Canvas(bitmap))
            val output=java.io.ByteArrayOutputStream()
            check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,output))
            require(output.size()<=524288) { "通知图片传输超过大小限制" }
            return Bundle().apply { putByteArray("png",output.toByteArray()) }
        } finally { bitmap.recycle() }
    }
    fun post(context:Context,request:Bundle):Bundle {
        require(request.getInt("userId",-1)==Process.myUid()/100000) { "通知用户不匹配" }
        val id=requireNotNull(request.getString("nodeId"));require(id.isNotBlank() && id.length<=256)
        val title=request.getString("title").orEmpty();val text=request.getString("text").orEmpty()
        require(title.length<=32768 && text.length<=32768)
        val channel=requireNotNull(request.getString("channel"));require(channel in setOf("NORMAL","SILENT"))
        val expiry=request.getLong("expiresAt")
        require(expiry>SystemClock.elapsedRealtime() && expiry-SystemClock.elapsedRealtime()<=5000) { "通知请求已过期" }
        val manager=context.getSystemService(NotificationManager::class.java) ?: error("通知服务不可用")
        if(Build.VERSION.SDK_INT>=33)check(context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED) { "请在系统设置中允许应弦发送通知" }
        check(manager.areNotificationsEnabled()) { "应弦通知已被系统禁用" }
        val channelId="hukori.automation.${channel.lowercase()}"
        manager.createNotificationChannel(NotificationChannel(channelId,if(channel=="SILENT")"自动化静默通知" else "自动化通知",
            if(channel=="SILENT")NotificationManager.IMPORTANCE_LOW else NotificationManager.IMPORTANCE_DEFAULT))
        check(manager.getNotificationChannel(channelId).importance!=NotificationManager.IMPORTANCE_NONE) { "该通知渠道已被禁用" }
        val tag="hukori.node.$id"
        val open=PendingIntent.getActivity(context,0,Intent(context,MainActivity::class.java).setData(Uri.parse("hukori://notification/${Uri.encode(id)}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification=Notification.Builder(context,channelId).setSmallIcon(R.drawable.ic_hukori_mark).setContentTitle(title).setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text)).setOngoing(request.getBoolean("ongoing")).setContentIntent(open).setAutoCancel(!request.getBoolean("ongoing")).build()
        val gate=requireNotNull(request.getBinder("gate"));val input=Parcel.obtain();val output=Parcel.obtain()
        try { check(gate.transact(Protocol.TOAST_CHECK,input,output,0));output.readException();check(output.readInt()==1) { "通知请求已取消" } }
        finally { input.recycle();output.recycle() }
        check(SystemClock.elapsedRealtime()<expiry) { "通知请求已过期" }
        manager.notify(tag,0,notification)
        return Bundle().apply { putString("status","SUBMITTED");putString("tag",tag) }
    }
}
