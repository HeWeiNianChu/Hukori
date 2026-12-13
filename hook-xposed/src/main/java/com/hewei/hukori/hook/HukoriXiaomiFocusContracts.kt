package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodNotFoundException
import com.hewei.hukori.discovery.SystemDexMatch
import com.hewei.hukori.discovery.SystemDexResolver
import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery
import java.io.File

/** Inspects the installed receiver protocol. No plugin class is loaded or executed. */
internal object HukoriXiaomiFocusContracts {
    private const val factory = "miui.systemui.notification.focus.templateV3.TemplateFactoryV3"
    private const val sbn = "android.service.notification.StatusBarNotification"
    private const val context = "android.content.Context"
    private const val content = "com.android.systemui.plugins.miui.notification.FocusNotificationContent"
    private const val callback = "miui.systemui.notification.focus.InflateAndAuthCallBack"
    private val create = SystemMethodDescriptor(factory, "createTemplate",
        listOf(context, context, "org.json.JSONObject", sbn, "boolean", content, callback), "void")
    val queries = listOf(
        SystemMethodQuery("notification/xiaomi-focus-v3/dispatch/1", "miui.systemui.notification.focus.FocusNotifPreHandler",
            "fillParamsFocusNotification", "boolean", listOf(listOf(context, context, sbn, "org.json.JSONObject", "boolean", "boolean",
                content, callback, "com.android.systemui.plugins.NotificationListenerController\$NotificationProvider")),
            strings = listOf("param_v2"), invokes = listOf(create)),
        SystemMethodQuery("notification/xiaomi-focus-v3/template/1", factory, create.name, create.result, listOf(create.parameters),
            invokes = listOf(SystemMethodDescriptor(factory, "wrapNotification",
                listOf(context, "miui.systemui.notification.focus.model.Template", sbn, "org.json.JSONObject"), "void"))),
        SystemMethodQuery("notification/xiaomi-focus-v3/pictures/1", factory, "getBitmapBundle", "android.os.Bundle",
            listOf(listOf(sbn)), strings = listOf("miui.focus.pics")),
        SystemMethodQuery("notification/xiaomi-focus-v3/actions/1", "miui.systemui.notification.focus.moduleV3.ModuleViewHolder",
            "updateBundle", "void", listOf(listOf(sbn)), strings = listOf("miui.focus.actions")),
        SystemMethodQuery("notification/xiaomi-focus-v3/action-reference/1", "miui.systemui.notification.focus.moduleV3.ModuleButtonViewHolder",
            "buildAction", "android.app.Notification\$Action", listOf(listOf("miui.systemui.notification.focus.model.ActionInfo", sbn)),
            invokes = listOf(SystemMethodDescriptor("miui.systemui.notification.focus.model.ActionInfo", "getAction", emptyList(), "java.lang.String"))),
    )
    fun select(results: Map<SystemMethodQuery, Result<SystemDexMatch>>): Boolean {
        queries.forEach { query -> results.getValue(query).exceptionOrNull()?.let { failure ->
            if(failure !is SystemMethodNotFoundException) throw failure
        } }
        return queries.all { results.getValue(it).isSuccess }
    }
    fun inspect(resolver: SystemDexResolver, files: List<File>, identity: String): Boolean =
        select(resolver.locateAll(queries, files, identity))
}
