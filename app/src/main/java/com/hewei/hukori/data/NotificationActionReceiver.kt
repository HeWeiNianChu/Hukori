package com.hewei.hukori.data

import android.content.*
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.runtime.NativeNotificationHost

/** Explicit, non-exported receiver; PendingIntents contain only opaque callback identity. */
class NotificationActionReceiver:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        val pending=goAsync()
        AppNotificationBridge.dispatch({
            try {
                val event=NativeNotificationHost.event(intent)
                val repository=(context.applicationContext as HukoriApplication).repository
                val reconnect=repository.runtime.value==null
                if(reconnect)com.hewei.hukori.ipc.ServiceDiscovery.find(com.hewei.hukori.ipc.ServiceDiscovery.RUNTIME)?.let(repository::connect)
                val runtime=repository.runtime.value ?: error("系统后端未连接")
                if(reconnect)runtime.notificationAppReady()
                runtime.notificationCallback(event[0],event[1],event[2],event[3])
            } catch(t:Exception) { android.util.Log.e("HukoriNotifications","Notification callback rejected",t) }
            finally { pending.finish() }
        },{ pending.finish() })
    }
}
