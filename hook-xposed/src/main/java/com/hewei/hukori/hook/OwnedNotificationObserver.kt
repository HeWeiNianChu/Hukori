package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.hewei.hukori.model.NotificationPublisher
import com.hewei.hukori.runtime.NativeNotificationHost
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One system-registered listener per runtime user, alive only while owned leases exist.
 * Registration contract checked in Android 13/16 framework DEX; no Hook or polling.
 */
internal class OwnedNotificationObserver(private val user:Int,
    private val removed:(NotificationPublisher,String,String)->Unit,private val disconnected:()->Unit):AutoCloseable {
    private val live=AtomicBoolean(true)
    private val connected=CountDownLatch(1)
    private val register=NotificationListenerService::class.java.getMethod("registerAsSystemService",Context::class.java,ComponentName::class.java,Int::class.javaPrimitiveType)
    private val unregister=NotificationListenerService::class.java.getMethod("unregisterAsSystemService")
    private val listener=object:NotificationListenerService() {
        override fun onListenerConnected() { connected.countDown() }
        override fun onListenerDisconnected() { if(live.get())disconnected() }
        override fun onNotificationRemoved(sbn:StatusBarNotification?) {
            if(!live.get() || sbn==null || sbn.user!=android.os.UserHandle.getUserHandleForUid(user*100000) || sbn.tag?.startsWith(NativeNotificationHost.PREFIX)!=true)return
            val publisher=when(sbn.packageName) { "com.hewei.hukori"->NotificationPublisher.APP;"com.android.systemui"->NotificationPublisher.SYSTEM_UI;else->return }
            val key=sbn.notification.extras.getString(NativeNotificationHost.KEY) ?: return
            val token=sbn.notification.extras.getString(NativeNotificationHost.TOKEN) ?: return
            if(key.length==64 && token.length<=128)removed(publisher,key,token)
        }
    }
    private var attempted=false
    fun start(context:Context) {
        check(!attempted);attempted=true
        register.invoke(listener,context,ComponentName("android",OwnedNotificationObserver::class.java.name),user)
        check(connected.await(5,TimeUnit.SECONDS)) { "通知删除监听尚未就绪" }
    }
    override fun close() {
        live.set(false)
        if(attempted) { unregister.invoke(listener);attempted=false }
    }
}
