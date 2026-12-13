package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.service.notification.StatusBarNotification
import java.lang.reflect.Method

/** Prepared native access. The service owns this lease, but borrows NMS, its lock and handler. */
internal interface NotificationHideAccess : AutoCloseable {
    val lock: Any
    val listeners: Any
    val handler: Handler
    val supportsSilence: Boolean
    val hooks: Map<String, Method>
    fun ranking(info: Any): Any?
    fun remove(info: Any, sbn: StatusBarNotification, ranking: Any?)
    fun prepare(record: Any): List<Runnable>
    fun lightClone(sbn: StatusBarNotification): StatusBarNotification
    fun sanitizeBubble(sbn: StatusBarNotification)
    fun records(): Map<*, *>
    fun sbn(value: Any): StatusBarNotification
    fun systemUi(info: Any): Boolean
    fun targets(): List<Any>
}

/** NMS service helpers preserve native URI grants, redaction, trimming and ranking construction. */
internal class NotificationHideBindings private constructor(loader: ClassLoader, context: Context, private val service: SystemControlAccess.Service) : NotificationHideAccess {
    val m = SystemBarMembers(loader)
    private val nmsName = "com.android.server.notification.NotificationManagerService"
    private val recordName = "com.android.server.notification.NotificationRecord"
    private val infoName = "com.android.server.notification.ManagedServices\$ManagedServiceInfo"
    private val listenersName = "$nmsName\$NotificationListeners"
    val nms: Any = if (m.type(nmsName).isInstance(service.binder)) service.binder else
        requireNotNull(m.field(service.binder.javaClass.name, "this\$0", nmsName).get(service.binder))
    override val lock = requireNotNull(m.field(nmsName, "mNotificationLock").get(nms))
    override val listeners = requireNotNull(m.field(nmsName, "mListeners").get(nms))
    override val handler = m.field(nmsName, "mHandler").get(nms) as Handler
    private val records = m.field(nmsName, "mNotificationsByKey")
    private val record = HukoriNotificationContracts.record(m.type(recordName), StatusBarNotification::class.java)
    private val component = m.field(infoName, "component", "android.content.ComponentName")
    private val uid = m.field(infoName, "uid", "int")
    private val systemUiAppId = context.packageManager.getApplicationInfo("com.android.systemui", 0).uid % 100000
    val getServices = m.method(listenersName, "getServices", "java.util.List")
    private val rankingName = "android.service.notification.NotificationRankingUpdate"
    val ranking = m.method(nmsName, "makeRankingUpdateLocked", rankingName, infoName)
    val removed = m.method(listenersName, "notifyRemoved", "void", infoName, "android.service.notification.StatusBarNotification", rankingName,
        "android.service.notification.NotificationStats", "int")
    val posted = m.method(listenersName, "notifyPosted", "void", infoName, "android.service.notification.StatusBarNotification", rankingName)
    val modern = m.optional(listenersName, "prepareNotifyPostedLocked", "java.util.List", recordName, recordName, "boolean")
    val prepare = modern ?: m.method(listenersName, "notifyPostedLocked", "void", recordName, recordName, "boolean")
    val visibility = m.optional(nmsName, "isVisibleToListener", "boolean", "android.service.notification.StatusBarNotification", "int", infoName)
        ?: m.method(nmsName, "isVisibleToListener", "boolean", "android.service.notification.StatusBarNotification", infoName)
    val trim = m.method("$nmsName\$TrimCache", "ForListener", "android.service.notification.StatusBarNotification", infoName)
    val removeRecord = m.method(nmsName, "removeFromNotificationListsLocked", "boolean", recordName)
    val mute: Method? = m.optional(nmsName, "shouldMuteNotificationLocked", "boolean", recordName)
        ?: m.optional("com.android.server.notification.NotificationAttentionHelper", "shouldMuteNotificationLocked", "boolean", recordName,
            "com.android.server.notification.NotificationAttentionHelper\$Signals")
        ?: m.optional("com.android.server.notification.NotificationAttentionHelper", "shouldMuteNotificationLocked", "int", recordName,
            "com.android.server.notification.NotificationAttentionHelper\$Signals", "boolean")
    override val supportsSilence get() = mute != null
    override val hooks: Map<String, Method> = run {
        mapOf("visible" to visibility, "services" to getServices, "trim" to trim, "posted" to posted, "removeRecord" to removeRecord)
            .forEach { (id, method) -> m.hook(id, method) }
        m.hook("listenerAdded", m.method(listenersName, "onServiceAdded", "void", infoName))
        mute?.let { m.hook("mute", it) }
        m.verifyHooks()
    }
    private val cloneLight = m.method("android.service.notification.StatusBarNotification", "cloneLight", "android.service.notification.StatusBarNotification")
    override fun lightClone(sbn: StatusBarNotification): StatusBarNotification = cloneLight.invoke(sbn) as StatusBarNotification
    override fun ranking(info: Any): Any? = ranking.invoke(nms, info)
    override fun remove(info: Any, sbn: StatusBarNotification, ranking: Any?) {
        removed.invoke(listeners, info, sbn, ranking, null, 6) // USER_STOPPED; no NMS record cancellation.
    }
    override fun prepare(record: Any): List<Runnable> {
        val result = prepare.invoke(listeners, record, null, true)
        return if (modern != null) (result as List<*>).map { it as Runnable } else emptyList()
    }
    private val bubble = m.optionalType("android.app.Notification\$BubbleMetadata")
    private val bubbleGet = bubble?.let { m.method("android.app.Notification", "getBubbleMetadata", it.name) }
    private val bubbleSet = bubble?.let { m.method("android.app.Notification", "setBubbleMetadata", "void", it.name) }
    private val flagsGet = bubble?.let { m.method(it.name, "getFlags", "int") }
    private val flagsSet = bubble?.let { m.method(it.name, "setFlags", "void", "int") }
    private val autoExpand = bubble?.let { m.field(it.name, "FLAG_AUTO_EXPAND_BUBBLE", "int").getInt(null) }
    private val creator = bubble?.let { m.field(it.name, "CREATOR").get(null) as android.os.Parcelable.Creator<*> }
    override fun sanitizeBubble(sbn: StatusBarNotification) {
        val metadata = bubbleGet?.invoke(sbn.notification) as? android.os.Parcelable ?: return
        val parcel = android.os.Parcel.obtain()
        try {
            metadata.writeToParcel(parcel, 0); parcel.setDataPosition(0)
            val clone = requireNotNull(creator).createFromParcel(parcel)
            flagsSet!!.invoke(clone, (flagsGet!!.invoke(clone) as Int) and requireNotNull(autoExpand).inv())
            bubbleSet!!.invoke(sbn.notification, clone)
        } finally { parcel.recycle() }
    }
    override fun records(): Map<*, *> = records.get(nms) as Map<*, *>
    override fun sbn(value: Any): StatusBarNotification = record.read(value) as StatusBarNotification
    override fun systemUi(info: Any): Boolean = (component.get(info) as? ComponentName)?.packageName == "com.android.systemui" && uid.getInt(info) % 100000 == systemUiAppId
    override fun targets(): List<Any> = (getServices.invoke(listeners) as List<*>).also { check(it.size <= 256) }.filterNotNull().filter(::systemUi).also { check(it.size <= 1) { "SystemUI 通知监听器来源不唯一" } }
    override fun close() = service.close()
    companion object {
        fun create(loader: ClassLoader, context: Context): NotificationHideBindings {
            val service = SystemControlAccess(loader).service("notification", "android.app.INotificationManager")
            try { return NotificationHideBindings(loader, context, service) }
            catch (t: Throwable) {
                try { service.close() } catch (cleanup: Throwable) { t.addSuppressed(cleanup); throw com.hewei.hukori.runtime.ControlBindingFailure(service, t) }
                throw t
            }
        }
    }
}
