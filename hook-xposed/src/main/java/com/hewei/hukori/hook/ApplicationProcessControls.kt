package com.hewei.hukori.hook

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.lang.reflect.Method

internal class ApplicationProcessControls(private val context: Context, access: SystemControlAccess, private val user: Int) : InteractionAction() {
    private val am = access.service("activity", "android.app.IActivityManager")
    private val amType = access.type("com.android.server.am.ActivityManagerService")
    private val processType = access.type("com.android.server.am.ProcessRecord")
    private val local by lazy { am.api.also { check(amType.isInstance(it)) { "进程操作需要本地 AMS" } } }
    private val target by lazy { HukoriCallTarget(am.api, am.type) }
    private val running by lazy { target.required("getRunningAppProcesses", List::class.java) }
    private fun optional(name: String, result: Class<*>, vararg args: Class<*>): Method? =
        try { ApplicationMembers.method(amType, name, result, *args) } catch(_: NoSuchMethodException) { null }
    private val getProcess by lazy { optional("getProcessRecordLocked", processType, String::class.java, Integer.TYPE)
        ?: ApplicationMembers.method(amType, "getProcessRecordLocked", processType, String::class.java, Integer.TYPE, java.lang.Boolean.TYPE) }
    private val add by lazy { optional("addAppLocked", processType, ApplicationInfo::class.java, String::class.java, java.lang.Boolean.TYPE, String::class.java, Integer.TYPE)
        ?: ApplicationMembers.method(amType, "addAppLocked", processType, ApplicationInfo::class.java, String::class.java, java.lang.Boolean.TYPE, String::class.java) }
    private val pid by lazy { try { ApplicationMembers.field(processType, "mPid") { it == Integer.TYPE } }
        catch(_: NoSuchFieldException) { ApplicationMembers.field(processType, "pid") { it == Integer.TYPE } } }
    private val startSequence by lazy { try { ApplicationMembers.field(processType, "mStartSeq") { it == java.lang.Long.TYPE } }
        catch(_: NoSuchFieldException) { ApplicationMembers.field(processType, "startSeq") { it == java.lang.Long.TYPE } } }
    private data class Candidate(val row: ApplicationServiceRuntime.Process, val record: Any, val sequence: Long)
    private val uid by lazy { ApplicationMembers.field(processType, "uid") { it == Integer.TYPE } }
    private val name by lazy { ApplicationMembers.field(processType, "processName") { it == String::class.java } }
    private val persistent by lazy { ApplicationMembers.method(processType, "isPersistent", java.lang.Boolean.TYPE) }
    private val kill by lazy { applicationProcessKillMethod(processType) }
    override val valid get() = am.valid
    private fun lookup(name: String, uid: Int): Any? = if(getProcess.parameterCount == 2) ApplicationMembers.call(getProcess, local, name, uid)
        else ApplicationMembers.call(getProcess, local, name, uid, true)
    private fun protected(app: ApplicationInfo) = app.uid % 100000 < 10000 || app.flags and ApplicationInfo.FLAG_PERSISTENT != 0 ||
        app.packageName in setOf("android", "com.android.systemui", "com.hewei.hukori")
    private fun eligibleUid(target: Int, killing: Boolean = false) {
        require(target / 100000 == user && target % 100000 >= 10000) { "保留系统或其他用户进程" }
        val packages = context.packageManager.getPackagesForUid(target) ?: throw CapabilityUnavailable("无法确认进程共享 UID 身份")
        require(packages.size == 1) { "保留多应用共享 UID 的进程" }
        require(packages.none {
            val app = context.packageManager.getApplicationInfo(it, 0)
            protected(app) || killing && app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        }) { "保留应弦、必要系统组件及共享 UID" }
    }
    override fun execute(plan: SystemControlPlan, token: RunToken): Any {
        local; getProcess; pid; uid; name; persistent
        if(plan.provider == ApplicationServices.START_PROCESS) {
            val start = add
            return applicationServiceBatch(user, ApplicationServices.packages(plan), token) { pkg, submitted ->
                val info = context.packageManager.getApplicationInfo(pkg, 0); eligibleUid(info.uid)
                require(info.enabled && info.flags and ApplicationInfo.FLAG_SUSPENDED == 0) { "应用已禁用或挂起" }
                token.check()
                val status = synchronized(local) {
                    val current = lookup(info.processName, info.uid)
                    if(current != null && pid.getInt(current) > 0) "NO_OP" else {
                        token.check(); submitted()
                        val result = if(start.parameterCount == 5) ApplicationMembers.call(start, local, info, null, false, null, 0)
                            else ApplicationMembers.call(start, local, info, null, false, null)
                        if(result == null) "REJECTED" else "SUBMITTED"
                    }
                }
                mapOf("status" to status, "packageName" to pkg, "processName" to info.processName)
            }
        }
        check(plan.provider == ApplicationServices.KILL)
        val destroy = kill
        val values = running.invokeWithArguments() as? List<*> ?: throw CapabilityUnavailable("进程列表不可用")
        check(values.size < 4096) { "进程列表超过预算" }
        val requests = ApplicationServices.lines(plan.text("processes")).toSet()
        startSequence
        val snapshot = values.map {
            val process = it as? ActivityManager.RunningAppProcessInfo ?: throw CapabilityUnavailable("进程记录类型未知")
            ApplicationServiceRuntime.Process(process.processName, process.uid, process.pid)
        }
        val identities = synchronized(local) {
            snapshot.filter { it.name in requests && it.uid / 100000 == user && it.pid > 0 }.mapNotNull { row ->
                val record = lookup(row.name, row.uid) ?: return@mapNotNull null
                if(pid.getInt(record) != row.pid) null else Candidate(row, record, startSequence.getLong(record))
            }
        }
        return applicationServiceBatch(user, requests.toList(), token) { requested, submitted ->
            val candidates = identities.filter { it.row.name == requested }
            candidates.forEach { eligibleUid(it.row.uid, killing = true) }
            var count = 0
            for(candidate in candidates) {
                token.check()
                synchronized(local) {
                    val current = lookup(candidate.row.name, candidate.row.uid)
                    if(current != null && current === candidate.record && pid.getInt(current) == candidate.row.pid && uid.getInt(current) == candidate.row.uid && name.get(current) == candidate.row.name && startSequence.getLong(current) == candidate.sequence) {
                        require(ApplicationMembers.call(persistent, current) == false) { "保留持久系统进程" }
                        token.check(); submitted()
                        if(destroy.parameterCount == 3) ApplicationMembers.call(destroy, current, "Hukori requested process termination", 13, true)
                        else ApplicationMembers.call(destroy, current, "Hukori requested process termination", true)
                        count++
                    }
                }
            }
            mapOf("status" to if(count == 0) "NO_OP" else "SUBMITTED", "processName" to requested, "count" to count)
        }
    }
    override fun close() = am.close()
}

internal fun applicationProcessKillMethod(type: Class<*>): Method =
    try { ApplicationMembers.method(type, "killLocked", Void.TYPE, String::class.java, Integer.TYPE, java.lang.Boolean.TYPE) }
    catch(_: NoSuchMethodException) { try { ApplicationMembers.method(type, "kill", Void.TYPE, String::class.java, Integer.TYPE, java.lang.Boolean.TYPE) }
        catch(_: NoSuchMethodException) { ApplicationMembers.method(type, "kill", Void.TYPE, String::class.java, java.lang.Boolean.TYPE) } }
