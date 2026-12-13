package com.hewei.hukori.hook

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.IBinder
import com.hewei.hukori.runtime.*
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.function.Consumer

/** Exact, prepared framework contracts. No method-name enumeration or Android/ROM gates. */
internal object ApplicationMembers {
    fun field(owner: Class<*>, name: String, static: Boolean = false, accepts: (Class<*>) -> Boolean): Field {
        var type: Class<*>? = owner
        while(type != null) {
            val found = try { type.getDeclaredField(name) } catch(_: NoSuchFieldException) { null }
            if(found != null) {
                check(Modifier.isStatic(found.modifiers) == static) { "字段归属不匹配：${owner.name}#$name" }
                check(accepts(found.type)) { "字段类型不匹配：${owner.name}#$name" }
                return found.apply { isAccessible = true }
            }
            type = type.superclass
        }
        throw NoSuchFieldException("${owner.name}#$name")
    }
    fun method(owner: Class<*>, name: String, result: Class<*>, vararg parameters: Class<*>): Method {
        var type: Class<*>? = owner
        while(type != null) {
            val found = try { type.getDeclaredMethod(name, *parameters) } catch(_: NoSuchMethodException) { null }
            if(found != null) {
                check(!Modifier.isStatic(found.modifiers)) { "方法归属不匹配：${owner.name}#$name" }
                check(found.returnType == result) { "返回类型不匹配：${owner.name}#$name" }
                return found.apply { isAccessible = true }
            }
            type = type.superclass
        }
        throw NoSuchMethodException("${owner.name}#$name")
    }
    fun call(method: Method, receiver: Any, vararg arguments: Any?): Any? =
        try { method.invoke(receiver, *arguments) } catch(t: InvocationTargetException) { throw t.targetException }
}

internal class ApplicationTaskAccess(private val access: SystemControlAccess, private val am: SystemControlAccess.Service,
    private val own: (SystemControlAccess.Service) -> SystemControlAccess.Service) {
    private val integer = Integer.TYPE
    private val boolean = java.lang.Boolean.TYPE
    val service: SystemControlAccess.Service by lazy {
        val type = try { access.type("android.app.IActivityTaskManager") } catch (_: ClassNotFoundException) { null }
        if (type == null) am else access.optionalService("activity_task", type.name)?.let(own) ?: am
    }
    private val target by lazy { HukoriCallTarget(service.api, service.type) }
    private val manager = HukoriCallTarget(am.api, am.type)
    private val listSlice by lazy { access.type("android.content.pm.ParceledListSlice") }
    private val recent by lazy { target.optional("getRecentTasks", listSlice, integer, integer, integer)
        ?: manager.required("getRecentTasks", listSlice, integer, integer, integer) }
    private val sliceList by lazy { ApplicationMembers.method(listSlice, "getList", List::class.java) }
    private val tasks by lazy { target.optional("getTasks", List::class.java, integer, boolean, boolean, integer) }
    private val legacyTasks by lazy { manager.required("getTasks", List::class.java, integer) }
    private val remove by lazy { target.optional("removeTask", boolean, integer) ?: manager.required("removeTask", boolean, integer) }
    private val start by lazy { target.optional("startActivityFromRecents", integer, integer, Bundle::class.java)
        ?: manager.required("startActivityFromRecents", integer, integer, Bundle::class.java) }
    private val finish by lazy {
        val clientType = try { access.type("android.app.IActivityClientController") } catch(_: ClassNotFoundException) { null }
        val client = clientType?.let { type -> target.optional("getActivityClientController", type)?.invokeWithArguments()?.let { HukoriCallTarget(it, type) } }
        client?.optional("finishActivity", boolean, IBinder::class.java, integer, Intent::class.java, integer)
            ?: target.optional("finishActivity", boolean, IBinder::class.java, integer, Intent::class.java, integer)
            ?: manager.required("finishActivity", boolean, IBinder::class.java, integer, Intent::class.java, integer)
    }
    private val runningType = ActivityManager.RunningTaskInfo::class.java
    private val recentType = ActivityManager.RecentTaskInfo::class.java
    private class Info(type: Class<*>) {
        val id = ApplicationMembers.field(type, "taskId") { it == Integer.TYPE }
        val user = ApplicationMembers.field(type, "userId") { it == Integer.TYPE }
        val display = ApplicationMembers.field(type, "displayId") { it == Integer.TYPE }
        val top = ApplicationMembers.field(type, "topActivity") { it == ComponentName::class.java }
        val base = ApplicationMembers.field(type, "baseIntent") { it == Intent::class.java }
        fun row(value: Any): ApplicationTask? {
            val component = (base.get(value) as? Intent)?.component ?: top.get(value) as? ComponentName ?: return null
            return ApplicationTask(id.getInt(value), component.packageName, user.getInt(value), display.getInt(value))
        }
    }
    private val recentInfo by lazy { Info(recentType) }
    private val runningInfo by lazy { Info(runningType) }
    private val focused by lazy {
        val root = try { access.type("android.app.ActivityTaskManager\$RootTaskInfo") } catch(_: ClassNotFoundException) { null }
        val modern = root?.let { target.optional("getFocusedRootTaskInfo", it) }
        if(modern != null) modern to ApplicationMembers.field(root!!, "displayId") { it == integer }
        else {
            val stack = access.type("android.app.ActivityManager\$StackInfo")
            target.required("getFocusedStackInfo", stack) to ApplicationMembers.field(stack, "displayId") { it == integer }
        }
    }
    data class Foreground(val task: Int, val user: Int, val component: ComponentName, val uid: Int)
    private val focusedIdentity by lazy { FocusedTaskIdentityReader(focused.first.type().returnType()) }
    private val legacyFocusedIdentity by lazy { LegacyFocusedTaskIdentityReader(service.api, access::type) }
    fun foreground(): Foreground {
        val reader = focusedIdentity
        if(!reader.hasActivityIdentity) return legacyFocusedIdentity.read()
        val row = focused.first.invokeWithArguments() ?: throw CapabilityUnavailable("当前没有焦点任务")
        return reader.read(row)
    }
    fun focusedDisplay(): Int = focused.let { (call, field) ->
        field.getInt(call.invokeWithArguments() ?: throw CapabilityUnavailable("当前没有焦点任务"))
    }
    private fun recentRows(user: Int): List<*> {
        val slice = recent.invokeWithArguments(LIMIT, 0, user) ?: throw CapabilityUnavailable("最近任务读取失败")
        val values = ApplicationMembers.call(sliceList, slice) as? List<*> ?: throw CapabilityUnavailable("最近任务类型未知")
        return values
    }
    data class Card(val id: Int, val packageName: String)
    data class Cards(val rows: List<Card>, val complete: Boolean) {
        fun contains(pkg: String): Boolean {
            if (rows.any { it.packageName == pkg }) return true
            if (!complete) throw CapabilityUnavailable("最近任务快照不完整")
            return false
        }
    }
    private val cardUser by lazy { ApplicationMembers.field(recentType, "userId") { it == integer } }
    fun cards(user: Int): Cards {
        val values = recentRows(user)
        var complete = values.size < LIMIT
        val ids = HashSet<Int>()
        val rows = ArrayList<Card>()
        for (value in values.take(LIMIT)) {
            val info = value as? ActivityManager.RecentTaskInfo
            if (info == null) { complete = false; continue }
            val owner = cardUser.getInt(info)
            if (owner < 0) { complete = false; continue }
            if (owner != user) continue
            val intent: Intent? = info.baseIntent
            val pkg = intent?.component?.packageName ?: intent?.`package`
            @Suppress("DEPRECATION") val id = info.persistentId
            if (pkg.isNullOrBlank() || id < 0 || !ids.add(id)) complete = false
            else rows += Card(id, pkg)
        }
        return Cards(rows, complete)
    }
    fun recent(user: Int): List<ApplicationTask> {
        val values = recentRows(user)
        check(values.size < LIMIT) { "最近任务超出读取预算，未执行操作" }
        return values.mapNotNull { recentInfo.row(recentType.cast(requireNotNull(it))) }.filter { it.user == user }
    }
    fun running(): List<ApplicationTask> {
        val full = tasks
        val values = (if(full != null) full.invokeWithArguments(LIMIT, false, false, -1) else legacyTasks.invokeWithArguments(LIMIT)) as? List<*>
            ?: throw CapabilityUnavailable("运行任务读取失败")
        check(values.size < LIMIT) { "运行任务超出读取预算，未执行操作" }
        return values.mapNotNull { runningInfo.row(runningType.cast(requireNotNull(it))) }
    }
    fun remove(task: Int): Boolean = remove.invokeWithArguments(task) as Boolean
    fun start(task: Int, display: Int): Int = start.invokeWithArguments(task,
        android.app.ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()) as Int
    fun finish(token: IBinder): Boolean = finish.invokeWithArguments(token, 0, null, 0) as Boolean // DONT_FINISH_TASK
    fun prepareFinish() { finish }
    fun prepareRemove() { remove }
    fun prepareStart() { start }
    companion object { const val LIMIT = 4096 }
}

internal data class ApplicationActivity(val token: IBinder, val packageName: String, val className: String,
    val user: Int, val task: Int, val display: Int, val visible: Boolean)

/** Copies only stable identity/token values under WM's own lock. Never mutates under that lock. */
internal class ApplicationActivityAccess(access: SystemControlAccess, service: SystemControlAccess.Service) {
    private val atm = access.type("com.android.server.wm.ActivityTaskManagerService")
    private val receiver = service.api.also { check(atm.isInstance(it)) { "Activity 快照需要本地系统服务" } }
    private val lock = ApplicationMembers.field(atm, "mGlobalLock") { it == access.type("com.android.server.wm.WindowManagerGlobalLock") }.get(receiver)
    private val record = access.type("com.android.server.wm.ActivityRecord")
    private val modernRoot = try { ApplicationMembers.field(atm, "mRootWindowContainer") { it == access.type("com.android.server.wm.RootWindowContainer") } }
        catch(_: NoSuchFieldException) { null }
    private val root = modernRoot ?: ApplicationMembers.field(atm, "mRootActivityContainer") { it == access.type("com.android.server.wm.RootActivityContainer") }
    private val tree = if(modernRoot == null) listOf("RootActivityContainer" to "mActivityDisplays", "ActivityDisplay" to "mStacks",
        "ActivityStack" to "mTaskHistory", "TaskRecord" to "mActivities").map { (type, name) ->
        ApplicationMembers.field(access.type("com.android.server.wm.$type"), name) { List::class.java.isAssignableFrom(it) }
    } else emptyList()
    private val enumerate = if(modernRoot != null) ApplicationMembers.method(access.type("com.android.server.wm.WindowContainer"),
        "forAllActivities", Void.TYPE, Consumer::class.java) else null
    private val info = ApplicationMembers.field(record, "info") { it == ActivityInfo::class.java }
    private val token = try { ApplicationMembers.field(record, "token") { IBinder::class.java.isAssignableFrom(it) } }
        catch(_: NoSuchFieldException) { ApplicationMembers.field(record, "appToken") { IBinder::class.java.isAssignableFrom(it) } }
    private val finishing = ApplicationMembers.field(record, "finishing") { it == java.lang.Boolean.TYPE }
    private val visibleCall = try { ApplicationMembers.method(record, "isVisible", java.lang.Boolean.TYPE) } catch(_: NoSuchMethodException) { null }
    private val visibleField = if(visibleCall == null) ApplicationMembers.field(record, "visible") { it == java.lang.Boolean.TYPE } else null
    private val taskType = access.type("com.android.server.wm." + if(modernRoot == null) "TaskRecord" else "Task")
    private val getTask = ApplicationMembers.method(record, if(modernRoot == null) "getTaskRecord" else "getTask", taskType)
    private val taskId = ApplicationMembers.field(taskType, if(modernRoot == null) "taskId" else "mTaskId") { it == Integer.TYPE }
    private val display = ApplicationMembers.method(record, "getDisplayId", Integer.TYPE)
    class VisibleTargets(val packages: Set<String>, val tasks: Set<Int>) {
        fun contains(card: ApplicationTaskAccess.Card) = card.packageName in packages || card.id in tasks
    }

    private fun isVisible(value: Any): Boolean = visibleCall?.let { ApplicationMembers.call(it, value) as Boolean } ?: visibleField!!.getBoolean(value)

    fun visibleTargets(user: Int): VisibleTargets = synchronized(lock) {
        val packages = HashSet<String>()
        val tasks = HashSet<Int>()
        visitRecords { value ->
            if (isVisible(value)) {
                val app = info.get(value) as ActivityInfo
                if (app.applicationInfo.uid / 100000 == user) {
                    packages += app.packageName
                    ApplicationMembers.call(getTask, value)?.let { tasks += taskId.getInt(it) }
                }
            }
        }
        VisibleTargets(packages, tasks)
    }

    fun snapshot(): List<ApplicationActivity> = synchronized(lock) {
        val rows = ArrayList<ApplicationActivity>()
        visitRecords { value ->
            if (!finishing.getBoolean(value)) {
                val app = info.get(value) as ActivityInfo
                val task = ApplicationMembers.call(getTask, value) ?: return@visitRecords
                rows += ApplicationActivity(token.get(value) as IBinder, app.packageName, app.name, app.applicationInfo.uid / 100000,
                    taskId.getInt(task), ApplicationMembers.call(display, value) as Int, isVisible(value))
            }
        }
        rows
    }

    private fun visitRecords(visitRecord: (Any) -> Unit) {
        var visited = 0
        fun take(value: Any) {
            check(++visited <= 8192) { "Activity 数量超出读取预算" }
            visitRecord(value)
        }
        val container = checkNotNull(root.get(receiver)) { "Activity 容器未就绪" }
        if(enumerate != null) ApplicationMembers.call(enumerate, container, Consumer<Any>(::take)) else {
            var containers = 0
            fun visit(value: Any, depth: Int) {
                check(++containers <= 32768) { "Activity 容器超出读取预算" }
                if(depth == tree.size) take(value) else {
                    val children = tree[depth].get(value) as List<*>
                    check(children.size <= 8192)
                    for(index in children.indices.reversed()) visit(requireNotNull(children[index]), depth + 1)
                }
            }
            visit(container, 0)
        }
    }
}
