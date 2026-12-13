package com.hewei.hukori.hook

import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.Field

/** A task's userId does not identify the user of its top Activity. */
internal class FocusedTaskIdentityReader(private val type: Class<*>) {
    private fun optional(name: String, fieldType: Class<*>): Field? = try {
        ApplicationMembers.field(type, name) { it == fieldType }
    } catch (_: NoSuchFieldException) { null }
    private val top = ApplicationMembers.field(type, "topActivity") { it == ComponentName::class.java }
    private val task = optional("taskId", Integer.TYPE)
        ?: ApplicationMembers.field(type, "stackId") { it == Integer.TYPE }
    private val activity = optional("topActivityInfo", ActivityInfo::class.java)
    val hasActivityIdentity get() = activity != null

    fun read(row: Any): ApplicationTaskAccess.Foreground {
        if(!type.isInstance(row)) throw CapabilityUnavailable("焦点任务类型不匹配")
        return identity(task.getInt(row), top.get(row) as? ComponentName, activity?.get(row) as? ActivityInfo)
    }

    companion object {
        fun identity(id: Int, component: ComponentName?, info: ActivityInfo?): ApplicationTaskAccess.Foreground {
            if(id < 0 || component == null || component.packageName.isBlank() || component.className.isBlank())
                throw CapabilityUnavailable("焦点任务身份不完整")
            val app = info?.applicationInfo ?: throw CapabilityUnavailable("焦点 Activity 身份不可确认")
            if(app.uid < 0 || info.packageName != component.packageName || app.packageName != component.packageName)
                throw CapabilityUnavailable("焦点 Activity 与应用身份不一致")
            return ApplicationTaskAccess.Foreground(id, app.uid / 100000, component, app.uid)
        }
    }
}

/** Legacy StackInfo lacks ActivityInfo. Read the same focused stack/top Activity under WM's lock. */
internal class LegacyFocusedTaskIdentityReader(private val service: Any, type: (String) -> Class<*>) {
    private val atm = type("com.android.server.wm.ActivityTaskManagerService")
    private val stackType = type("com.android.server.wm.ActivityStack")
    private val recordType = type("com.android.server.wm.ActivityRecord")
    private val lockType = type("com.android.server.wm.WindowManagerGlobalLock")
    private val lock = ApplicationMembers.field(atm, "mGlobalLock") { it == lockType }.run {
        if(!atm.isInstance(service)) throw CapabilityUnavailable("旧版焦点身份需要本地系统服务")
        get(service) ?: throw CapabilityUnavailable("窗口锁尚未就绪")
    }
    private val focused = ApplicationMembers.method(atm, "getTopDisplayFocusedStack", stackType)
    private val top = try { ApplicationMembers.method(stackType, "topRunningActivity", recordType) }
        catch(_: NoSuchMethodException) { ApplicationMembers.method(stackType, "topRunningActivityLocked", recordType) }
    private val stackId = try { ApplicationMembers.field(stackType, "mTaskId") { it == Integer.TYPE } }
        catch(_: NoSuchFieldException) { ApplicationMembers.field(stackType, "mStackId") { it == Integer.TYPE } }
    private val info = ApplicationMembers.field(recordType, "info") { it == ActivityInfo::class.java }
    private val intent = ApplicationMembers.field(recordType, "intent") { it == Intent::class.java }

    fun read(): ApplicationTaskAccess.Foreground = synchronized(lock) {
        val stack = ApplicationMembers.call(focused, service) ?: throw CapabilityUnavailable("当前没有焦点任务")
        val record = ApplicationMembers.call(top, stack) ?: throw CapabilityUnavailable("焦点任务没有当前 Activity")
        FocusedTaskIdentityReader.identity(stackId.getInt(stack), (intent.get(record) as? Intent)?.component,
            info.get(record) as? ActivityInfo)
    }
}
