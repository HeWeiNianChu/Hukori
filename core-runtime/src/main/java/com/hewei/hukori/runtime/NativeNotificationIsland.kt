package com.hewei.hukori.runtime

import android.app.Notification
import android.content.Context
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import com.hewei.hukori.model.*

/** Native Xiaomi payload schema, independently encoded; see notification-live-delivery.md for provenance. */
internal object NativeNotificationIsland {
    fun apply(context:Context,value:NotificationPublication,icon:Icon,actions:List<Notification.Action>,extras:Bundle,island:Boolean,focusProtocolVerified:Boolean=false):String {
        val spec=value.spec
        if(!spec.live || spec.island==NotificationIsland.OFF || spec.template==NotificationTemplate.MESSAGING)return ""
        val provider=context.packageManager.resolveContentProvider("miui.statusbar.notification.public",0)
        if(provider==null)return if(spec.island in setOf(NotificationIsland.XIAOMI_FOCUS,NotificationIsland.XIAOMI_ISLAND))"系统没有焦点通知接口" else ""
        val allowed=runCatching { context.contentResolver.call(Uri.parse("content://miui.statusbar.notification.public"),"canShowFocus",null,
            Bundle().apply { putString("package",context.packageName) })?.getBoolean("canShowFocus",false)==true }.getOrDefault(false)
        if(!allowed)return "系统未允许此发布来源使用焦点通知；保留原生通知"
        if(!island && !focusProtocolVerified)return "系统未提供已核对的焦点通知协议；保留原生通知"
        val useIsland=island && spec.island!=NotificationIsland.XIAOMI_FOCUS
        // Reference schema uses pic_ prefix (not dotted), including each matching resource key.
        extras.putBundle("miui.focus.pics",Bundle().apply { putParcelable("miui.focus.pic_main",icon) })
        extras.putBundle("miui.focus.actions",Bundle().apply { actions.take(2).forEachIndexed { i,a->putParcelable("miui.focus.action_$i",a) } })
        extras.putString("miui.focus.param",NativeNotificationFocusPayload.encode(spec,value.handle.key,actions.map { it.title.toString() },useIsland))
        return if(useIsland)"已提交原生超级岛模板；最终展示由系统决定" else "已提交原生焦点通知模板；最终展示由系统决定"
    }
}
