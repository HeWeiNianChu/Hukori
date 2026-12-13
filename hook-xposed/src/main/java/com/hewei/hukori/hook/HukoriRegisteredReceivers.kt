package com.hewei.hukori.hook

import android.content.IntentFilter
import android.os.IBinder
import android.os.IInterface
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/** A single, bounded lookup under AMS's own registration lock. No receiver enumeration,
 * Binder call, Hook, broadcast, provider access, or registration is performed under that lock. */
internal class HukoriRegisteredReceivers(private val ams: Any, type: (String) -> Class<*>) {
    private val service = type("com.android.server.am.ActivityManagerService")
    private val list = type("com.android.server.am.ReceiverList")
    private val filter = type("com.android.server.am.BroadcastFilter")
    private fun field(owner: Class<*>, name: String, expected: Class<*>): Field = owner.getDeclaredField(name).apply {
        require(this.type == expected && !Modifier.isStatic(modifiers)) { "系统广播注册字段不匹配：$name" }
        isAccessible = true
    }
    private val owner: Any
    private val registrations: Field
    init {
        require(service.isInstance(ams) && java.util.ArrayList::class.java.isAssignableFrom(list) && IntentFilter::class.java.isAssignableFrom(filter))
        // Android moved the table from AMS to BroadcastController; both still use the AMS lock.
        val direct = try { service.getDeclaredField("mRegisteredReceivers") } catch(_: NoSuchFieldException) { null }
        if(direct != null) {
            owner = ams
            registrations = field(service, "mRegisteredReceivers", java.util.HashMap::class.java)
        } else {
            val controller = type("com.android.server.am.BroadcastController")
            owner = requireNotNull(field(service, "mBroadcastController", controller).get(ams))
            check(field(controller, "mService", service).get(owner) === ams) { "广播控制器服务归属不匹配" }
            registrations = field(controller, "mRegisteredReceivers", java.util.HashMap::class.java)
        }
    }
    private val listOwner = field(list, "owner", service)
    private val listReceiver = field(list, "receiver", type("android.content.IIntentReceiver"))
    private val listUid = field(list, "uid", Integer.TYPE)
    private val listPid = field(list, "pid", Integer.TYPE)
    private val listUser = field(list, "userId", Integer.TYPE)
    private val filterList = field(filter, "receiverList", list)
    private val filterUid = field(filter, "owningUid", Integer.TYPE)
    private val filterUser = field(filter, "owningUserId", Integer.TYPE)
    private val filterPackage = field(filter, "packageName", String::class.java)
    private val permission = field(filter, "requiredPermission", String::class.java)

    fun ready(token: IBinder, uid: Int, pid: Int, user: Int) {
        require(uid >= 0 && pid > 0 && user >= 0)
        synchronized(ams) {
            val record = (registrations.get(owner) as Map<*, *>)[token] ?: error("系统没有此直接广播注册")
            check(list.isInstance(record) && listOwner.get(record) === ams)
            check((listReceiver.get(record) as IInterface).asBinder() == token && listUid.getInt(record) == uid && listPid.getInt(record) == pid) {
                "直接广播注册不属于当前 SystemUI 进程"
            }
            val registeredUser = listUser.getInt(record)
            check(registeredUser == user || registeredUser == -1) { "直接广播注册用户不匹配" }
            val filters = record as List<*>
            require(filters.size <= 128) { "直接广播过滤器超过预算" }
            check(filters.any { entry ->
                require(filter.isInstance(entry))
                filterList.get(entry) === record && filterUid.getInt(entry) == uid &&
                    filterUser.getInt(entry) == registeredUser && filterPackage.get(entry) == "com.android.systemui" &&
                    permission.get(entry).let { it == null || it == HukoriFloatingReply.PERMISSION } &&
                    (entry as IntentFilter).match(HukoriFloatingReply.ACTION, null, null, null, null, "Hukori") >= 0
            }) { "直接广播 action、权限或发布身份不匹配" }
        }
    }
}
