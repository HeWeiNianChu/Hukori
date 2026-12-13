@file:Suppress("DEPRECATION", "MissingPermission")
package com.hewei.hukori.hook

import android.app.PendingIntent
import android.content.Context
import android.telephony.SmsManager
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.InvocationTargetException

/** Sender preparation never submits a message. Fallback is selected before entering ISms. */
internal class HukoriSmsSender(private val context: Context) : AutoCloseable {
    private val access = SystemControlAccess(context.classLoader)
    private var service: SystemControlAccess.Service? = null
    private val managers = object : LinkedHashMap<Int, SmsManager>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, SmsManager>?) = size > 16
    }
    private val routes = HashMap<Boolean, HukoriSmsContracts.Send?>()
    private fun manager(sub: Int): SmsManager = managers.getOrPut(sub) {
        // Fragmentation in the legacy manager uses the supplied subscription directly.
        val create = try { SmsManager::class.java.getMethod("createForSubscriptionId", Integer.TYPE) } catch(_: NoSuchMethodException) { null }
        if(create != null) create.invoke(context.getSystemService(SmsManager::class.java)
            ?: throw CapabilityUnavailable("短信服务不可用"), sub) as SmsManager
        else SmsManager.getSmsManagerForSubscriptionId(sub)
    }
    fun divide(sub: Int, body: String): ArrayList<String> = manager(sub).divideMessage(body)
    private fun route(multipart: Boolean): HukoriSmsContracts.Send? {
        if(service?.valid==false) { service?.close(); service=null; routes.clear() }
        if(routes.containsKey(multipart)) return routes[multipart]
        val bound = service ?: access.optionalService("isms", "com.android.internal.telephony.ISms").also { service = it }
        if(bound==null) { routes[multipart]=null; return null }
        val value = try { HukoriSmsContracts.send(bound.type, PendingIntent::class.java, multipart) }
            catch(_: NoSuchMethodException) { null }
        routes[multipart] = value
        return value
    }
    /** Returns a prepared operation, allowing cancellation/SIM validation just before submission. */
    fun prepare(sub: Int, address: String, parts: ArrayList<String>, receipts: ArrayList<PendingIntent>): () -> Unit {
        val route = route(parts.size > 1)
        if(route != null) {
            val tag = if(route.attribution) runCatching { Context::class.java.getMethod("getAttributionTag").invoke(context) as? String }.getOrNull() else null
            val args = route.arguments(sub, context.hukoriOpPackageName, tag, address,
                if(parts.size == 1) parts.single() else parts, if(parts.size == 1) receipts.single() else receipts)
            val bound = requireNotNull(service)
            return {
                if(!bound.valid) throw CapabilityUnavailable("短信服务已失效，尚未提交")
                try { route.method.invoke(bound.api, *args); Unit } catch(t: InvocationTargetException) { throw t.targetException }
            }
        }
        // Old public send methods dereference ActivityThread.currentApplication(). Only use them
        // where that actual application and operation package belong to this execution identity.
        val app = Class.forName("android.app.ActivityThread", false, context.classLoader).getMethod("currentApplication").invoke(null) as? Context
        if(app == null || app.hukoriOpPackageName != context.hukoriOpPackageName || app.applicationInfo.uid != context.applicationInfo.uid)
            throw CapabilityUnavailable("当前短信接口没有保持调用身份的发送契约")
        val manager = manager(sub)
        return { if(parts.size == 1) manager.sendTextMessage(address, null, parts[0], receipts[0], null)
            else manager.sendMultipartTextMessage(address, null, parts, receipts, null) }
    }
    override fun close() { service?.close(); service = null; managers.clear(); routes.clear() }
}
