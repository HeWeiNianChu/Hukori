@file:Suppress("MissingPermission", "DEPRECATION")
package com.hewei.hukori.runtime

import android.app.*
import android.content.*
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.*
import com.hewei.hukori.model.*
import kotlinx.serialization.json.*

/** Shared native rendering for the manager and its authenticated SystemUI host. */
class NativeNotificationHost(private val context:Context,private val publisher:NotificationPublisher,
    private val icon:(String,Boolean)->Icon?,private val callbackComponent:ComponentName?=null,
    private val hostUser:Int=Process.myUid()/100000) {
    companion object {
        const val ACTION="com.hewei.hukori.NOTIFICATION_ACTION"
        const val PREFIX="hukori.notification."
        const val KEY="hukori.key"
        const val TOKEN="hukori.token"
        const val REPLY="hukori.reply"
        fun event(intent:Intent):List<String> {
            require(intent.action==ACTION && intent.data?.scheme=="hukori-notification")
            val parts=intent.data!!.pathSegments;require(parts.size==3)
            return listOf(parts[0],parts[1],parts[2],RemoteInput.getResultsFromIntent(intent)?.getCharSequence(REPLY)?.toString().orEmpty())
        }
    }
    private val manager=context.getSystemService(NotificationManager::class.java) ?: error("通知服务不可用")
    private fun present()=manager.activeNotifications.filter { it.tag?.startsWith(PREFIX)==true }
    fun exchange(user:Int,request:NotificationHostRequest,check:()->Unit={}):NotificationHostReply {
        var submitted=false
        return try { exchangeChecked(user,request,check) { submitted=true } }
        catch(t:Exception) { NotificationHostReply(if(submitted)"UNKNOWN" else "REJECTED",detail=(t.message ?: t.javaClass.simpleName).take(512)) }
    }
    private fun exchangeChecked(user:Int,request:NotificationHostRequest,check:()->Unit,onSubmit:()->Unit):NotificationHostReply {
        require(user==hostUser) { "通知宿主与用户不匹配" }
        check()
        if(request.operation=="LIST")return NotificationHostReply("SUBMITTED",present().associate { it.notification.extras.getString(KEY).orEmpty() to it.notification.extras.getString(TOKEN).orEmpty() })
        val value=request.publication
        val key=value?.handle?.key ?: request.key
        require(key.matches(Regex("[a-f0-9]{64}")))
        val tag=PREFIX+key
        val existing=if(request.operation=="POST")null else present().firstOrNull { it.tag==tag && it.id==0 }
        if(request.operation!="POST" && existing==null)return NotificationHostReply("ABSENT",detail="通知已被移除")
        if(request.operation=="REMOVE") {
            require(existing!!.notification.extras.getString(TOKEN)==request.token) { "通知代次已变化" }
            check();onSubmit();manager.cancel(tag,0);return NotificationHostReply("SUBMITTED")
        }
        require(request.operation in setOf("POST","UPDATE") && value!=null && value.handle.user==user && value.handle.publisher==publisher)
        if(request.operation=="UPDATE" && existing!!.notification.extras.getString(TOKEN)!=request.token)
            return NotificationHostReply("ABSENT",detail="通知代次已变化")
        val spec=value.spec;NotificationSpecs.validate(spec,deferred=false)
        check(manager.areNotificationsEnabled()) { "该发布来源的通知被系统禁用" }
        val channelId=NotificationSpecs.channelId(spec)
        if(manager.getNotificationChannel(channelId)==null)manager.createNotificationChannel(NativeNotificationChannels.create(spec))
        val channel=manager.getNotificationChannel(channelId)
        check(channel.importance!=NotificationManager.IMPORTANCE_NONE) { "该通知渠道被系统禁用" }
        fun callback(action:String,mutable:Boolean=false):PendingIntent {
            val intent=Intent(ACTION).setPackage(context.packageName).setData(Uri.Builder().scheme("hukori-notification").authority("callback").appendPath(key).appendPath(value.token).appendPath(action).build())
            if(callbackComponent!=null)intent.component=callbackComponent
            val flags=PendingIntent.FLAG_UPDATE_CURRENT or if(mutable)if(Build.VERSION.SDK_INT>=31)PendingIntent.FLAG_MUTABLE else 0 else PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(context,0,intent,flags)
        }
        val small=icon(spec.smallIcon,true) ?: Icon.createWithResource(context,android.R.drawable.ic_dialog_info)
        val builder=Notification.Builder(context,channelId).setSmallIcon(small).setContentTitle(spec.title).setContentText(spec.text)
            .setSubText(spec.summary.takeIf { it.isNotEmpty() }).setOngoing(spec.ongoing || spec.live).setOnlyAlertOnce(spec.onlyAlertOnce)
            .setAutoCancel(spec.autoCancel && spec.bodyActions.isEmpty() && !spec.ongoing && !spec.live).setShowWhen(spec.showWhen)
            .setVisibility(when(spec.visibility) { "PUBLIC"->Notification.VISIBILITY_PUBLIC;"SECRET"->Notification.VISIBILITY_SECRET;else->Notification.VISIBILITY_PRIVATE })
            .setDeleteIntent(callback("dismiss"))
        if(spec.whenMillis>0)builder.setWhen(spec.whenMillis)
        if(spec.group.isNotEmpty())builder.setGroup("hukori.${spec.group}").setGroupSummary(spec.groupSummary)
        icon(spec.largeIcon,false)?.let(builder::setLargeIcon)
        if(spec.bodyActions.isEmpty()) {
            val open=Intent().setComponent(ComponentName("com.hewei.hukori","com.hewei.hukori.MainActivity"))
                .setData(Uri.parse("hukori://notification/$key")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            builder.setContentIntent(PendingIntent.getActivity(context,0,open,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        } else builder.setContentIntent(callback("body"))
        val actions=spec.buttons.map { button->
            val action=Notification.Action.Builder(icon(button.icon,true),button.label,callback(button.id,button.reply))
            if(button.reply)action.addRemoteInput(RemoteInput.Builder(REPLY).setLabel(button.replyLabel).setAllowFreeFormInput(true).build())
            if(Build.VERSION.SDK_INT>=28)action.setSemanticAction(if(button.reply)Notification.Action.SEMANTIC_ACTION_REPLY else Notification.Action.SEMANTIC_ACTION_NONE)
            action.build().also(builder::addAction)
        }
        when(spec.template) {
            NotificationTemplate.TEXT->builder.setStyle(Notification.BigTextStyle().bigText(spec.text).setSummaryText(spec.summary.takeIf(String::isNotBlank)))
            NotificationTemplate.IMAGE->{
                val picture=icon(spec.image,false) ?: error("大图不可用")
                if(Build.VERSION.SDK_INT>=31)builder.setStyle(Notification.BigPictureStyle().bigPicture(picture).setSummaryText(spec.text))
                else { val drawable=picture.loadDrawable(context) ?: error("图片无法加载");val bitmap=android.graphics.Bitmap.createBitmap(512,512,android.graphics.Bitmap.Config.ARGB_8888);drawable.setBounds(0,0,512,512);drawable.draw(android.graphics.Canvas(bitmap));builder.setStyle(Notification.BigPictureStyle().bigPicture(bitmap).setSummaryText(spec.text)) }
            }
            NotificationTemplate.PROGRESS->{
                val maximum=spec.progressMax.toInt();val progress=spec.progress.toInt()
                require(maximum>0 && progress in 0..maximum)
                if(Build.VERSION.SDK_INT>=36) {
                    val style=Notification.ProgressStyle().setProgress(progress).setProgressIndeterminate(spec.indeterminate)
                    val segments=spec.segments.ifEmpty { listOf(NotificationSegment(maximum)) }
                    require(segments.sumOf { it.length.toLong() }==maximum.toLong()) { "分段长度之和须等于最大进度" }
                    segments.forEach { style.addProgressSegment(Notification.ProgressStyle.Segment(it.length).apply { if(it.color!=0)setColor(it.color) }) }
                    builder.setStyle(style)
                } else builder.setProgress(maximum,progress,spec.indeterminate)
                val stage=spec.stage.toInt();require(stage>=0)
                spec.stages.getOrNull(stage)?.let(builder::setSubText)
            }
            NotificationTemplate.TIMER->{
                val end=spec.timerEndMillis.toLongOrNull() ?: error("计时器需要 Unix 毫秒时间")
                require(end>0);builder.setWhen(end).setUsesChronometer(true).setChronometerCountDown(spec.countdown).setShowWhen(true)
            }
            NotificationTemplate.MESSAGING->{
                val style=if(Build.VERSION.SDK_INT>=28)Notification.MessagingStyle(Person.Builder().setName(spec.person).build()).setGroupConversation(spec.groupConversation)
                    else Notification.MessagingStyle(spec.person)
                if(spec.conversation.isNotBlank())style.setConversationTitle(spec.conversation)
                spec.messages.forEach { message->
                    require(message.timestamp>=0)
                    val time=message.timestamp.takeIf { it>0 } ?: System.currentTimeMillis()
                    if(Build.VERSION.SDK_INT>=28)style.addMessage(Notification.MessagingStyle.Message(message.text,time,
                        if(message.outgoing)null else Person.Builder().setName(message.sender.ifBlank { "联系人" }).apply { icon(message.avatar,false)?.let(::setIcon) }.build()))
                    else style.addMessage(message.text,time,if(message.outgoing)null as CharSequence? else message.sender)
                }
                builder.setCategory(Notification.CATEGORY_MESSAGE).setStyle(style)
            }
        }
        val live=spec.live && spec.title.isNotBlank() && !spec.groupSummary && spec.template in setOf(NotificationTemplate.TEXT,NotificationTemplate.PROGRESS,NotificationTemplate.TIMER) && Build.VERSION.SDK_INT>=36 && manager.canPostPromotedNotifications() && channel.importance>=NotificationManager.IMPORTANCE_LOW
        if(Build.VERSION.SDK_INT>=36)builder.setRequestPromotedOngoing(live).setShortCriticalText(spec.summary.take(7).ifEmpty { spec.title.take(7) })
        val nameRequested=spec.publisherName.isNotBlank()
        val nameSupported=nameRequested && publisher==NotificationPublisher.SYSTEM_UI &&
            context.checkSelfPermission("android.permission.SUBSTITUTE_NOTIFICATION_APP_NAME")==android.content.pm.PackageManager.PERMISSION_GRANTED
        val extras=Bundle().apply {
            if(nameSupported)putString("android.substName",spec.publisherName)
            putString(KEY,key);putString(TOKEN,value.token)
            spec.extras.forEach { (k,v)->when { v.isString->putString(k,v.content);v.booleanOrNull!=null->putBoolean(k,v.boolean);v.longOrNull!=null->putLong(k,v.long);v.doubleOrNull!=null->putDouble(k,v.double) } }
        }
        val vendor=NativeNotificationIsland.apply(context,value,small,actions,extras,request.islandSupported,request.focusProtocolVerified)
        builder.addExtras(extras)
        val notification=builder.build()
        check()
        // Reject updates already known to be absent/replaced. Android's public notify API
        // has no atomic update-if-present operation; a concurrent system dismissal is separate.
        if(request.operation=="UPDATE" && present().none { it.tag==tag && it.id==0 && it.notification.extras.getString(TOKEN)==request.token })return NotificationHostReply("ABSENT")
        onSubmit();manager.notify(tag,0,notification)
        return NotificationHostReply("SUBMITTED",detail=listOf(
            vendor.ifEmpty { if(spec.live && !live)"已发布原生通知；此系统或通知设置未提供实时提升能力" else "" },
            if(nameRequested && !nameSupported)"发布来源不支持自定义显示名称，已保留系统名称" else ""
        ).filter(String::isNotEmpty).joinToString("；"),promoted=live)
    }
}
