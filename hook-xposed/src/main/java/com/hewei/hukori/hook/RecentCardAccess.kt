package com.hewei.hukori.hook

import android.content.Intent
import com.hewei.hukori.runtime.CapabilityUnavailable

/** Recheck the candidate in the live recent list. Only reads run under the window manager lock. */
internal class RecentCardAccess(access: SystemControlAccess, service: SystemControlAccess.Service) {
    private val atm = access.type("com.android.server.wm.ActivityTaskManagerService")
    private val receiver = service.api.also { require(atm.isInstance(it)) }
    private val lock = requireNotNull(ApplicationMembers.field(atm, "mGlobalLock") {
        it == access.type("com.android.server.wm.WindowManagerGlobalLock")
    }.get(receiver))
    private val recentType = access.type("com.android.server.wm.RecentTasks")
    private val recents = ApplicationMembers.field(atm, "mRecentTasks") { it == recentType }
    // Android 10 has both a WM Task and a TaskRecord. The lookup result decides which owns the identity.
    private val taskType = recentType.getDeclaredMethod("getTask", Integer.TYPE).returnType.also {
        require(it.name in setOf("com.android.server.wm.Task", "com.android.server.wm.TaskRecord") && it === access.type(it.name))
    }
    private val get = ApplicationMembers.method(recentType, "getTask", taskType, Integer.TYPE)
    private val userId = ApplicationMembers.field(taskType, if (taskType.simpleName == "TaskRecord") "userId" else "mUserId") { it == Integer.TYPE }
    private val intent = ApplicationMembers.method(taskType, "getBaseIntent", Intent::class.java)
    private val visibleChildren by lazy {
        try { ApplicationMembers.method(taskType, "hasVisibleChildren", java.lang.Boolean.TYPE) } catch (_: NoSuchMethodException) { null }
    }
    private val visibleUid by lazy {
        val type = try { access.type("com.android.server.wm.VisibleActivityProcessTracker") } catch (_: ClassNotFoundException) { null }
        if (type == null) null else try {
            val field = ApplicationMembers.field(atm, "mVisibleActivityProcessTracker") { it == type }
            val tracker = requireNotNull(field.get(receiver))
            tracker to ApplicationMembers.method(type, "hasVisibleActivity", java.lang.Boolean.TYPE, Integer.TYPE)
        } catch (_: NoSuchFieldException) { null } catch (_: NoSuchMethodException) { null }
    }

    enum class Guard { ELIGIBLE, ABSENT, VISIBLE, CHECK_ACTIVITIES }

    fun check(card: ApplicationTaskAccess.Card, user: Int, uid: Int, keepVisible: Boolean): Guard {
        val tracker = if (keepVisible) visibleUid else null
        val children = if (keepVisible) visibleChildren else null
        return synchronized(lock) {
            val list = recents.get(receiver) ?: throw CapabilityUnavailable("最近任务服务未就绪")
            val task = ApplicationMembers.call(get, list, card.id) ?: return@synchronized Guard.ABSENT
            if (userId.getInt(task) != user) return@synchronized Guard.ABSENT
            val base = ApplicationMembers.call(intent, task) as? Intent
            val pkg = base?.component?.packageName ?: base?.`package` ?: throw CapabilityUnavailable("无法复核任务所属应用")
            when {
                pkg != card.packageName -> Guard.ABSENT
                !keepVisible -> Guard.ELIGIBLE
                tracker == null || children == null -> Guard.CHECK_ACTIVITIES
                ApplicationMembers.call(children, task) == true || ApplicationMembers.call(tracker.second, tracker.first, uid) == true -> Guard.VISIBLE
                else -> Guard.ELIGIBLE
            }
        }
    }
}
