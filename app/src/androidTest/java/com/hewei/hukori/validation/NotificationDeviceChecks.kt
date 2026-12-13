package com.hewei.hukori.validation

import android.app.*
import android.content.*
import android.graphics.Bitmap
import android.os.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.NativeNotificationChannels
import com.hewei.hukori.runtime.NativeNotificationHost
import com.hewei.hukori.ui.*
import com.hewei.hukori.ui.design.HukoriAppTheme
import com.hewei.hukori.ui.design.HukoriThemeMode
import com.hewei.hukori.ui.icons.NotificationIcons
import top.yukonga.miuix.kmp.basic.*
import java.io.File
import java.util.concurrent.*

/** Native API and Compose checks in a new unprivileged package; no framework connection. */
object NotificationDeviceChecks {
    @JvmStatic fun run(runner:Instrumentation) {
        val context=runner.targetContext
        check(context.packageName=="com.hewei.hukori.notificationlive.editorcheck")
        val directory=File(context.getExternalFilesDir(null),"notification-check").apply { mkdirs() }
        val results=mutableListOf<String>()
        var activity:ComponentActivity?=null
        val received=LinkedBlockingQueue<List<String>>()
        val receiver=object:BroadcastReceiver() { override fun onReceive(c:Context,i:Intent) { runCatching { received.add(NativeNotificationHost.event(i)) } } }
        var registered=false
        val manager=context.getSystemService(NotificationManager::class.java)
        val key="a".repeat(64)
        val createdChannels=mutableSetOf<String>()
        try {
            // Channel creation is silent. Inspect every finite combination without sounding
            // or vibrating the device, and remove only channels created by this invocation.
            for(kind in listOf("NORMAL","SILENT","IMPORTANT"))for(sound in NotificationAlert.entries)for(vibration in NotificationAlert.entries) {
                val preset=NotificationSpec(channel=kind,sound=sound,vibration=vibration)
                val channel=NativeNotificationChannels.create(preset)
                val old=manager.getNotificationChannel(channel.id)
                if(old==null) { createdChannels+=channel.id;manager.createNotificationChannel(channel) }
                val stored=manager.getNotificationChannel(channel.id)
                check(stored.importance==channel.importance)
                if(old==null) {
                    if(sound==NotificationAlert.OFF)check(stored.sound==null)
                    if(sound==NotificationAlert.ON)check(stored.sound==android.provider.Settings.System.DEFAULT_NOTIFICATION_URI)
                    if(vibration!=NotificationAlert.CHANNEL_DEFAULT)check(stored.shouldVibrate()==(vibration==NotificationAlert.ON))
                }
            }
            results+="27 native alert presets verified without audible/vibration delivery"

            val filter=IntentFilter(NativeNotificationHost.ACTION).apply { addDataScheme("hukori-notification") }
            androidx.core.content.ContextCompat.registerReceiver(context,receiver,filter,androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            registered=true
            val host=NativeNotificationHost(context,NotificationPublisher.APP,{id,small->NotificationIcons.resolve(context,id,small)})
            val user=Process.myUid()/100000
            val body=DialogActionStep(node=ScriptNode(source="notificationReply"))
            val spec=NotificationSpec(title="应弦独立通知测试",text="仅使用测试包通知",smallIcon="code",largeIcon="app://${context.packageName}",
                channel="SILENT",sound=NotificationAlert.OFF,vibration=NotificationAlert.OFF,
                autoCancel=false,bodyActions=listOf(body),buttons=listOf(NotificationButton(id="reply",label="回复",reply=true,actions=listOf(body))))
            var value=NotificationPublication(NotificationHandle(user,"fixture","node",key,NotificationPublisher.APP),spec,token="owned-fixture")
            fun exchange(operation:String)=host.exchange(user,NotificationHostRequest(operation,value,token=value.token)).also { check(it.status=="SUBMITTED") { it.toString() } }
            fun notification():Notification {
                // Test-only bounded settling wait for the asynchronous NMS submission, never a product state source.
                val until=SystemClock.elapsedRealtime()+5000
                while(true) {
                    manager.activeNotifications.firstOrNull { it.tag==NativeNotificationHost.PREFIX+key }?.let { return it.notification }
                    check(SystemClock.elapsedRealtime()<until) { "Owned notification not posted" }
                    SystemClock.sleep(25)
                }
            }
            exchange("POST")
            val first=notification()
            check(first.channelId==NotificationSpecs.channelId(spec))
            value=value.copy(spec=spec.copy(publisherName="不应冒充来源"))
            check(exchange("UPDATE").detail.contains("不支持自定义显示名称"))
            value=value.copy(spec=spec)
            check(first.smallIcon.loadDrawable(context)!=null && first.getLargeIcon().loadDrawable(context)!=null)
            check(first.actions.single().remoteInputs.single().allowFreeFormInput)
            first.contentIntent.send()
            check(received.poll(3,TimeUnit.SECONDS)?.get(2)=="body")
            val fill=Intent();RemoteInput.addResultsToIntent(first.actions.single().remoteInputs,fill,Bundle().apply { putCharSequence(NativeNotificationHost.REPLY,"保留类型的回复") })
            first.actions.single().actionIntent.send(context,0,fill)
            check(received.poll(3,TimeUnit.SECONDS)?.get(3)=="保留类型的回复")
            results+="native icons, body PendingIntent, mutable RemoteInput passed"
            for(template in NotificationTemplate.entries) {
                value=value.copy(spec=spec.copy(template=template,live=template==NotificationTemplate.PROGRESS,progress="35",progressMax="100",
                    image="app://${context.packageName}",timerEndMillis=(System.currentTimeMillis()+60000).toString(),
                    messages=listOf(NotificationMessage(text="消息一",sender="联系人"),NotificationMessage(text="回复",outgoing=true))))
                exchange("UPDATE")
            }
            results+="five native templates and update accepted"
            check(host.exchange(user,NotificationHostRequest("UPDATE",value,token="stale")).status=="ABSENT")
            check(host.exchange(user,NotificationHostRequest("REMOVE",key=key,token=value.token)).status=="SUBMITTED")
            SystemClock.sleep(100)
            check(host.exchange(user,NotificationHostRequest("UPDATE",value,token=value.token)).status=="ABSENT")
            results+="stale generation and absent update rejected"
            val image=File(directory,"source.png")
            val bitmap=Bitmap.createBitmap(32,32,Bitmap.Config.ARGB_8888);bitmap.eraseColor(android.graphics.Color.BLUE)
            image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) };bitmap.recycle()
            val imported=NotificationIcons.import(context,android.net.Uri.fromFile(image).toString(),false)
            check(NotificationIcons.resolve(context,imported,false)?.loadDrawable(context)!=null)
            results+="bounded owned image import passed"
            activity=runner.startActivitySync(Intent(context,com.hewei.hukori.MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
            val app=context.applicationContext as HukoriApplication
            val vm=HukoriViewModel(app)
            fun texts(node:android.view.accessibility.AccessibilityNodeInfo?):List<String> = if(node==null)emptyList() else
                listOfNotNull(node.text?.toString())+(0 until node.childCount).flatMap { texts(node.getChild(it)) }
            fun awaitText(text:String) {
                val end=SystemClock.elapsedRealtime()+8000
                while(text !in texts(runner.uiAutomation.rootInActiveWindow)) {
                    check(SystemClock.elapsedRealtime()<end) { "Missing UI: $text" };SystemClock.sleep(50)
                }
            }
            awaitText("一键指令")
            for(mode in listOf(HukoriThemeMode.LIGHT,HukoriThemeMode.DARK,HukoriThemeMode.MONET_LIGHT,HukoriThemeMode.MONET_DARK)) {
                runner.runOnMainSync {
                    activity!!.setContent {
                        HukoriAppTheme(themeMode=mode) {
                            var node by remember { mutableStateOf(ScriptNode(provider=SystemControls.POST,configuration=NotificationSpecs.config(spec))) }
                            Scaffold { padding->Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) { NotificationFields(vm,node){node=it} } }
                        }
                    }
                }
                awaitText("发布来源");awaitText("通知样式")
                runner.waitForIdleSync();SystemClock.sleep(200)
                val screen=runner.uiAutomation.takeScreenshot()!!
                File(directory,"notification-editor-${mode.name.lowercase()}.png").outputStream().use { screen.compress(Bitmap.CompressFormat.PNG,100,it) };screen.recycle()
            }
            results+="Miuix notification editor labels verified and rendered in four themes"
            NotificationDraftChecks.run(runner,activity!!,vm,results,directory)
            File(directory,"result.txt").writeText(results.joinToString("\n"))
            runner.finish(Activity.RESULT_OK,Bundle().apply { putString("stream","HUKORI_NOTIFICATION PASS\n"+results.joinToString("\n")) })
        } catch(t:Throwable) {
            File(directory,"partial-results.txt").writeText(results.joinToString("\n"))
            File(directory,"failure.txt").writeText(android.util.Log.getStackTraceString(t))
            runner.finish(Activity.RESULT_CANCELED,Bundle().apply { putString("stream","HUKORI_NOTIFICATION FAIL\n"+android.util.Log.getStackTraceString(t)) })
        } finally {
            manager.cancel(NativeNotificationHost.PREFIX+key,0)
            createdChannels.forEach(manager::deleteNotificationChannel)
            if(registered)context.unregisterReceiver(receiver)
            activity?.let { a->runner.runOnMainSync { a.finish() } }
        }
    }
}
