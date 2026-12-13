package com.hewei.hukori.hook

import com.hewei.hukori.runtime.AppInfoFocusedActivity

/**
 * Actual per-display focus, prepared from complete local ATM layouts, never task
 * recency. Modern: DisplayContent.mFocusedApp. Legacy: the display's focused
 * stack/topRunningActivityLocked. Both copy identity under WM's own lock; no
 * Binder, PM lookup or reflection discovery occurs while that lock is held.
 */
internal class HukoriApplicationFocus(private val receiver: Any, type: (String) -> Class<*>) {
    private val atm = type("com.android.server.wm.ActivityTaskManagerService")
    private val modernRoot = try {
        val rootType = type("com.android.server.wm.RootWindowContainer")
        ApplicationMembers.field(atm, "mRootWindowContainer") { it == rootType }
    } catch(_: ClassNotFoundException) { null } catch(_: NoSuchFieldException) { null }
    private val rootType = modernRoot?.type ?: type("com.android.server.wm.RootActivityContainer")
    private val displayType = type("com.android.server.wm." + if(modernRoot != null) "DisplayContent" else "ActivityDisplay")
    private val recordType = type("com.android.server.wm.ActivityRecord")
    private val infoType = type("android.content.pm.ActivityInfo")
    private val globalLock = ApplicationMembers.field(atm, "mGlobalLock") { it == type("com.android.server.wm.WindowManagerGlobalLock") }
    private val root = modernRoot ?: ApplicationMembers.field(atm, "mRootActivityContainer") { it == rootType }
    private val display = ApplicationMembers.method(rootType, if(modernRoot != null) "getDisplayContent" else "getActivityDisplay", displayType, Integer.TYPE)
    private val focusedApp = if(modernRoot != null) ApplicationMembers.field(displayType, "mFocusedApp") { it == recordType } else null
    private val stackType = if(modernRoot == null) type("com.android.server.wm.ActivityStack") else null
    private val focusedStack = stackType?.let { ApplicationMembers.method(displayType, "getFocusedStack", it) }
    private val top = stackType?.let { ApplicationMembers.method(it, "topRunningActivityLocked", recordType) }
    private val user = ApplicationMembers.field(recordType, "mUserId") { it == Integer.TYPE }
    private val info = ApplicationMembers.field(recordType, "info") { it == infoType }
    private val pkg = ApplicationMembers.field(infoType, "packageName") { it == String::class.java }
    private val name = ApplicationMembers.field(infoType, "name") { it == String::class.java }
    private val lock: Any
    init {
        require(atm.isInstance(receiver)) { "按显示屏读取焦点需要本地 ActivityTaskManagerService" }
        lock = requireNotNull(globalLock.get(receiver)) { "窗口锁未就绪" }
    }
    fun packageName(userId: Int, displayId: Int): String? = activity(userId, displayId)?.packageName
    fun activity(userId: Int, displayId: Int): AppInfoFocusedActivity? = synchronized(lock) {
        val container = requireNotNull(root.get(receiver)) { "Activity 容器未就绪" }
        val selected = ApplicationMembers.call(display, container, displayId) ?: return@synchronized null
        val activity = if(focusedApp != null) focusedApp.get(selected) else {
            val stack = ApplicationMembers.call(requireNotNull(focusedStack), selected) ?: return@synchronized null
            ApplicationMembers.call(requireNotNull(top), stack)
        } ?: return@synchronized null
        if(user.getInt(activity) != userId) return@synchronized null
        val details = requireNotNull(info.get(activity))
        val packageName = pkg.get(details) as? String ?: return@synchronized null
        AppInfoFocusedActivity(packageName, name.get(details) as? String)
    }
}
