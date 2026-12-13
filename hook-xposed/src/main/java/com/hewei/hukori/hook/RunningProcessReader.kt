package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.SystemStateRuntime

/** Includes live ANR/crashing, cached, service and isolated processes, unlike the public list.
 * Locks follow AMS's process-lock -> PID-map order. No Binder, disk I/O or waiting under them. */
internal class RunningProcessReader(private val owner: Any, processType: Class<*>) {
    private val processLock = StateConditionMembers.optionalField(owner.javaClass, "mProcLock")?.get(owner) ?: owner
    private val pids = requireNotNull(StateConditionMembers.field(owner.javaClass, "mPidsSelfLocked").get(owner))
    private val size = ApplicationMembers.method(pids.javaClass, "size", Integer.TYPE)
    private val valueAt = ApplicationMembers.method(pids.javaClass, "valueAt", processType, Integer.TYPE)
    private val uid = StateConditionMembers.field(processType, "uid", Integer.TYPE)
    private val pid = StateConditionMembers.optionalField(processType, "mPid", Integer.TYPE)
        ?: StateConditionMembers.field(processType, "pid", Integer.TYPE)
    private val killed = StateConditionMembers.optionalField(processType, "mKilled", java.lang.Boolean.TYPE)
        ?: StateConditionMembers.field(processType, "killed", java.lang.Boolean.TYPE)
    private val packages = try {
        // Newer samples keep this on ProcessRecord, with inherited UID/killed fields.
        ApplicationMembers.method(processType, "getProcessPackageNames", Array<String>::class.java)
    } catch (_: NoSuchMethodException) {
        ApplicationMembers.method(processType, "getPackageList", Array<String>::class.java)
    }
    fun read(user: Int): List<SystemStateRuntime.Process> = synchronized(processLock) {
        val records = synchronized(pids) {
            val count = ApplicationMembers.call(size, pids) as Int
            if(count !in 0..4096) throw CapabilityUnavailable("系统进程表超出读取预算")
            List(count) { requireNotNull(ApplicationMembers.call(valueAt, pids, it)) }
        }
        records.filter { pid.getInt(it) > 0 && !killed.getBoolean(it) }.mapNotNull { record ->
            val ownerUid = uid.getInt(record)
            if(ownerUid < 0) throw CapabilityUnavailable("进程用户身份不完整")
            if(ownerUid / 100000 != user) return@mapNotNull null
            val names = ApplicationMembers.call(packages, record) as? Array<*> ?: throw CapabilityUnavailable("进程所属应用不完整")
            if(names.size !in 1..256 || names.any { it !is String || it.isBlank() || it.length > 255 }) throw CapabilityUnavailable("进程包列表不完整或超出预算")
            SystemStateRuntime.Process(ownerUid, names.map { it as String })
        }
    }
}
