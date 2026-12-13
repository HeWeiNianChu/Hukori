@file:Suppress("MissingPermission")
package com.hewei.hukori.hook

import android.app.PendingIntent
import android.app.AppOpsManager
import android.content.Context
import android.net.Uri
import android.os.*
import android.service.notification.StatusBarNotification
import com.hewei.hukori.ipc.Protocol
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*

internal class NotificationControls(private val context:Context,private val access:SystemControlAccess,private val user:Int,
    private val service:SystemControlAccess.Service,private val floatingReady:(Int,RunToken)->HukoriFloatingReply.Profile):SystemControlBinding {
    private val appOps=context.getSystemService(AppOpsManager::class.java) ?: throw CapabilityUnavailable("通知访问权限服务不可用")
    private val selectedUser=UserHandle.getUserHandleForUid(user*100000)
    private val allUsers=UserHandle::class.java.getField("ALL").get(null) as UserHandle
    private val int=Int::class.javaPrimitiveType!!
    private val active by lazy {
        val method=HukoriMethodContracts.optional(service.type,"getActiveNotifications",Array<StatusBarNotification>::class.java,String::class.java)
            ?: throw CapabilityUnavailable("通知快照接口契约不匹配")
        ControlCalls(SystemControlAccess.fixed(HukoriMethodContracts.bind(service.api,method),0,context.hukoriOpPackageName),Any::class.java)
    }
    private val cancel by lazy {
        val route=HukoriNotificationContracts.cancel(service.type)
        var method=HukoriMethodContracts.bind(service.api,route.method)
        if(route.opPackage)method=SystemControlAccess.fixed(method,1,context.hukoriOpPackageName)
        ControlCalls(SystemControlAccess.fixed(method,3,user),Void.TYPE,String::class.java,String::class.java,int)
    }
    override val valid get()=service.valid
    private val targeted by lazy { NmsNotificationLookup.create(service,access) }
    private data class Snapshot(val records:List<NotificationRecordSnapshot>,val page:ControlPage)
    private fun snapshot(token:RunToken,buttons:Boolean=true):Snapshot {
        token.check()
        val raw=targeted?.snapshot() ?: rawSnapshot()
        if(raw.isEmpty()) {
            // AOSP NMS returns an empty array on a denied app-op; that is not proof of absence.
            val mode=appOps.checkOpNoThrow("android:access_notifications",Process.myUid(),"android")
            if(mode!=AppOpsManager.MODE_ALLOWED && mode!=AppOpsManager.MODE_DEFAULT)throw CapabilityUnavailable("系统拒绝读取通知")
        }
        var complete=raw.size<=1000;var bytes=0
        val records=ArrayList<NotificationRecordSnapshot>();val rows=ArrayList<Map<String,Any?>>()
        for(item in raw.take(1000)) {
            token.check();val sbn=item.sbn
            if(sbn.user!=selectedUser && sbn.user!=allUsers)continue
            val notificationUser=if(sbn.user==allUsers)-1 else user
            val extras=sbn.notification.extras
            val title=extras.getCharSequence("android.title")?.toString().orEmpty()
            val text=extras.getCharSequence("android.bigText")?.toString() ?: extras.getCharSequence("android.text")?.toString().orEmpty()
            val identity=listOf(sbn.key,sbn.packageName,sbn.tag,sbn.notification.channelId)
            val actions=sbn.notification.actions.orEmpty()
            val buttons=if(!buttons) emptyList() else actions.take(128).mapIndexed { index,action ->
                val label=action.title?.take(1024)?.toString()
                mapOf("index" to index+1,"label" to label,"labelTruncated" to ((action.title?.length?:0)>1024))
            }
            val chars=title.length+text.length+identity.sumOf { it?.length?:0 }+buttons.sumOf { (it["label"] as? String)?.length?:0 }
            if(title.length>32768 || text.length>32768 || identity.any { (it?.length?:0)>32768 } || bytes+chars>262144) { complete=false;continue }
            bytes+=chars
            records+=item
            rows+=mapOf("key" to sbn.key,"packageName" to sbn.packageName,"notificationId" to sbn.id,"tag" to sbn.tag,
                "channelId" to sbn.notification.channelId,"title" to title,"text" to text,"postTime" to sbn.postTime,"userId" to notificationUser,
                "ongoing" to sbn.isOngoing,"buttons" to buttons,"buttonsComplete" to (actions.size<=128 && buttons.none { it["labelTruncated"]==true }))
        }
        return Snapshot(records,ControlPage(rows,complete,raw.size.coerceAtMost(1000)))
    }
    override fun read(plan:SystemControlPlan,token:RunToken):Any=snapshot(token,false).page
    override fun matches(plan:SystemControlPlan,value:Any):Boolean=(value as ControlPage).exists { ControlResults.notification(plan,it) }
    override fun execute(plan:SystemControlPlan,token:RunToken):Any {
        token.check()
        val snapshot=snapshot(token,plan.provider==SystemControls.NOTIFICATIONS)
        val matched=snapshot.page.items.filter { ControlResults.notification(plan,it) }.sortedByDescending { it["postTime"] as Long }
        if(plan.provider==SystemControls.NOTIFICATIONS) {
            val limit=plan.int("limit");return ControlPage(matched.take(limit),snapshot.page.complete && matched.size<=limit,snapshot.page.scanned).output()
        }
        if(!snapshot.page.complete)throw CapabilityUnavailable("通知快照不完整，未提交操作")
        val chosen=if(plan.text("selection")=="ALL")matched else matched.take(1)
        val byKey=snapshot.records.associateBy { it.sbn.key }
        val candidates=chosen.map { byKey.getValue(it["key"] as String) }
        val results=NotificationBatch.run(candidates,{ it.sbn.key },token::check,{ before->
            val source=targeted
            if(source!=null)source.find(before.sbn.key) else {
                val raw=rawSnapshot()
                if(raw.size>1000)throw CapabilityUnavailable("通知复核结果不完整")
                if(raw.isEmpty())checkAccess()
                raw.firstOrNull { it.sbn.key==before.sbn.key }
            }
        },{ before,after->
            (after.sbn.user==selectedUser || after.sbn.user==allUsers) &&
                if(before.revision!=null)before.revision===after.revision else sameNotification(before.sbn,after.sbn)
        },{ record->
            val current=record.sbn
                when(plan.provider) {
                    SystemControls.REMOVE->{
                        if(current.user!=selectedUser)throw CapabilityUnavailable("全局通知无法按当前用户精确移除")
                        cancel.notification(current.packageName,current.tag,current.id)
                    }
                    SystemControls.CLICK->{
                        val pending=current.notification.contentIntent ?: current.notification.fullScreenIntent ?: throw CapabilityUnavailable("通知没有正文点击入口")
                        pending.send()
                    }
                    SystemControls.BUTTON,SystemControls.REPLY->{
                        val buttons=current.notification.actions.orEmpty()
                        val button=if(plan.text("buttonBy")=="INDEX")buttons.getOrNull(plan.int("buttonIndex")-1)
                            else buttons.firstOrNull { plan.text("buttonBy")!="FLOATING_REPLY" && plan.matches("buttonLabel",it.title?.toString().orEmpty()) }
                        if(button==null && plan.provider==SystemControls.BUTTON && (plan.text("buttonBy")=="FLOATING_REPLY" ||
                            plan.text("buttonBy")=="LABEL" && plan.text("buttonLabelMode","EXACT")=="EXACT" && plan.text("buttonLabel") in floatingLabels)) {
                            floatingReply(record,token)
                        } else {
                            val pending=button?.actionIntent ?: throw CapabilityUnavailable("没有匹配的通知按钮")
                            if(plan.provider==SystemControls.REPLY) {
                                val inputs=button.remoteInputs.orEmpty().filter { it.allowFreeFormInput }
                                val key=plan.text("replyKey")
                                val input=if(key.isNotBlank())inputs.singleOrNull { it.resultKey==key } else inputs.singleOrNull()
                                requireNotNull(input) { "回复输入不存在或有多个输入，请指定输入键" }
                                val fill=android.content.Intent()
                                android.app.RemoteInput.addResultsToIntent(arrayOf(input),fill,Bundle().apply { putCharSequence(input.resultKey,plan.text("replyText")) })
                                if(Build.VERSION.SDK_INT>=28)android.app.RemoteInput.setResultsSource(fill,android.app.RemoteInput.SOURCE_FREE_FORM_INPUT)
                                pending.send(context,0,fill)
                            } else {
                                if(button.remoteInputs?.any { it.allowFreeFormInput }==true)throw CapabilityUnavailable("该按钮需要输入，请使用回复通知动作")
                                pending.send()
                            }
                        }
                    }
                    else->error("未知通知动作")
                }
        },{ e->e is PendingIntent.CanceledException || e is CapabilityUnavailable || e is SecurityException || e is IllegalArgumentException })
        return mapOf("status" to when { chosen.isEmpty()->"NO_MATCH";results.all { it["status"]=="SUBMITTED" }->"SUBMITTED";else->"PARTIAL" },"items" to results,"count" to results.size)
    }
    private fun checkAccess() {
        val mode=appOps.checkOpNoThrow("android:access_notifications",Process.myUid(),"android")
        if(mode!=AppOpsManager.MODE_ALLOWED && mode!=AppOpsManager.MODE_DEFAULT)throw CapabilityUnavailable("系统拒绝读取通知")
    }
    private fun rawSnapshot():List<NotificationRecordSnapshot> {
        val raw=active.value() as? Array<*> ?: throw CapabilityUnavailable("通知服务没有返回有效快照")
        return raw.take(1001).map { NotificationRecordSnapshot(it as? StatusBarNotification ?: throw CapabilityUnavailable("通知快照包含未知类型")) }
    }
    private fun sameNotification(a:StatusBarNotification,b:StatusBarNotification):Boolean {
        if(a.key!=b.key || a.postTime!=b.postTime || a.hukoriUid!=b.hukoriUid || a.user!=b.user)return false
        val x=a.notification;val y=b.notification
        if(x.flags!=y.flags || x.contentIntent!=y.contentIntent || x.fullScreenIntent!=y.fullScreenIntent || x.channelId!=y.channelId)return false
        if(listOf("android.title","android.text","android.bigText").any { x.extras.getCharSequence(it)?.toString()!=y.extras.getCharSequence(it)?.toString() })return false
        val left=x.actions.orEmpty();val right=y.actions.orEmpty()
        return left.size==right.size && left.indices.all { i->
            left[i].title?.toString()==right[i].title?.toString() && left[i].actionIntent==right[i].actionIntent &&
                left[i].remoteInputs.orEmpty().map { it.resultKey to it.allowFreeFormInput }==right[i].remoteInputs.orEmpty().map { it.resultKey to it.allowFreeFormInput }
        }
    }
    private val floatingLabels=setOf("浮窗回复","懸浮視窗回覆","Reply in floating window")
    private fun floatingReply(record:NotificationRecordSnapshot,token:RunToken) {
        val sbn=record.sbn
        if(sbn.user!=selectedUser)throw CapabilityUnavailable("浮窗回复要求明确的通知用户")
        val pending=sbn.notification.contentIntent ?: sbn.notification.fullScreenIntent ?: throw CapabilityUnavailable("通知没有浮窗入口")
        val activity=HukoriMethodContracts.optional(PendingIntent::class.java,"isActivity",java.lang.Boolean.TYPE)
            ?: throw CapabilityUnavailable("无法确认通知浮窗入口类型")
        if(HukoriMethodContracts.invoke(activity,pending)!=true)throw CapabilityUnavailable("浮窗回复需要 Activity 通知入口")
        val profile=floatingReady(user,token)
        // Readiness is a separate Binder operation; the notification can change while it runs.
        val current=targeted?.find(sbn.key) ?: if(targeted==null)rawSnapshot().let { raw->
            if(raw.size>1000)throw CapabilityUnavailable("通知复核结果不完整")
            if(raw.isEmpty())checkAccess()
            raw.firstOrNull { it.sbn.key==sbn.key }
        } else null
        if(current==null || (record.revision!=null && current.revision!==record.revision) || !sameNotification(sbn,current.sbn))
            throw CapabilityUnavailable("通知已变化，未提交浮窗请求")
        token.check()
        val intent=android.content.Intent(HukoriFloatingReply.ACTION).setPackage("com.android.systemui")
        intent.putExtra("pendingIntent",pending)
            .putExtra("packageName",sbn.packageName).putExtra("userId",user).putExtra("uId",sbn.hukoriUid).putExtra("entryKey",sbn.key)
        if(profile==HukoriFloatingReply.Profile.SMALL_REPLY) {
            val get=HukoriMethodContracts.optional(StatusBarNotification::class.java,"getOpPkg",String::class.java)
                ?: throw CapabilityUnavailable("通知缺少发布包身份")
            intent.putExtra("opPkg",HukoriMethodContracts.invoke(get,sbn) as String)
        }
        token.check();context.sendBroadcast(intent,HukoriFloatingReply.PERMISSION)
    }
    override fun close()=service.close()
}
internal data class NotificationRecordSnapshot(val sbn:StatusBarNotification,val revision:Any?=null)

/** Reuses the NMS ownership/lock contract already verified by ApplicationEventSources. No Hook. */
internal class NmsNotificationLookup private constructor(private val nms:Any,private val lock:Any,
    private val entries:java.lang.reflect.Field,private val sbn:HukoriNotificationContracts.Record) {
    private fun records()=entries.get(nms) as? Map<*,*> ?: throw CapabilityUnavailable("通知服务索引类型不匹配")
    private fun snapshot(record:Any)=NotificationRecordSnapshot(
        (sbn.read(record) as? StatusBarNotification)?.clone() ?: throw CapabilityUnavailable("通知记录类型不匹配"),record)
    fun snapshot():List<NotificationRecordSnapshot> = synchronized(lock) { records().values.take(1001).map { snapshot(requireNotNull(it)) } }
    fun find(key:String):NotificationRecordSnapshot? = synchronized(lock) { records()[key]?.let(::snapshot) }
    companion object {
        fun create(service:SystemControlAccess.Service,access:SystemControlAccess):NmsNotificationLookup? = try {
            val type=access.type("com.android.server.notification.NotificationManagerService")
            val nms=if(type.isInstance(service.binder))service.binder else service.binder.javaClass.getDeclaredField("this\$0").apply {
                require(this.type==type);isAccessible=true
            }.get(service.binder)
            require(type.isInstance(nms))
            val lock=type.getDeclaredField("mNotificationLock").apply { isAccessible=true }.get(nms)
            val entries=type.getDeclaredField("mNotificationsByKey").apply { isAccessible=true }
            require(Map::class.java.isAssignableFrom(entries.type))
            val get=HukoriNotificationContracts.record(access.type("com.android.server.notification.NotificationRecord"),StatusBarNotification::class.java)
            NmsNotificationLookup(requireNotNull(nms),requireNotNull(lock),entries,get)
        } catch(_:ReflectiveOperationException) { null } catch(_:IllegalArgumentException) { null } catch(_:SecurityException) { null }
    }
}

internal class NotificationPoster(private val context:Context,private val user:Int):SystemControlBinding {
    override fun execute(plan:SystemControlPlan,token:RunToken):Any {
        token.check()
        val gate=object:Binder() {
            override fun onTransact(code:Int,data:Parcel,reply:Parcel?,flags:Int):Boolean {
                if(code!=Protocol.TOAST_CHECK)return super.onTransact(code,data,reply,flags)
                reply?.writeNoException();reply?.writeInt(if(runCatching { token.check() }.isSuccess)1 else 0);return true
            }
        }
        val answer=context.contentResolver.call(Uri.parse("content://${Wire.AUTHORITY}"),Protocol.POST_NOTIFICATION,null,Bundle().apply {
            putInt("userId",user);putString("nodeId",plan.nodeId);putString("title",plan.text("title"));putString("text",plan.text("text"))
            putString("channel",plan.text("channel"));putBoolean("ongoing",plan.text("ongoing")=="ON")
            putLong("expiresAt",SystemClock.elapsedRealtime()+5000);putBinder("gate",gate)
        }) ?: throw CapabilityUnavailable("应弦通知发布桥接未响应")
        check(answer.getString("status")=="SUBMITTED") { answer.getString("error")?:"通知提交失败" }
        return mapOf("status" to "SUBMITTED","tag" to answer.getString("tag"),"notificationId" to 0)
    }
    override fun read(plan:SystemControlPlan,token:RunToken):Any=error("通知发布不是条件")
    override fun matches(plan:SystemControlPlan,value:Any):Boolean=error("通知发布不是条件")
}
