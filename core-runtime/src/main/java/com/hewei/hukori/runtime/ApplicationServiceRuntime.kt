package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.math.BigDecimal

/** Detached values only; platform locks and mutable records never escape the binding. */
object ApplicationServiceRuntime {
    data class Service(val component: ApplicationComponent, val uid: Int, val pid: Int, val restarting: Boolean)
    data class Process(val name: String, val uid: Int, val pid: Int)
    data class Services(val services: List<Service>, val processes: List<Process>, val complete: Boolean = true)
    data class Window(val user: Int?, val packageName: String?, val display: Int)
    data class Activity(val component: ApplicationComponent, val user: Int, val display: Int, val visible: Boolean)
    data class Activities(val display: Int, val values: List<Activity>)
    fun combine(plan: SystemControlPlan, targets: List<String>, match: (String) -> Boolean): Boolean {
        require(targets.isNotEmpty())
        return if(plan.text("combination") == "ALL") targets.all(match) else targets.any(match)
    }
    fun matches(plan: SystemControlPlan, user: Int, sample: Any): Boolean = when(plan.provider) {
        ApplicationServices.MEMORY -> {
            val bytes = sample as? Long ?: throw CapabilityUnavailable("可用内存格式未知")
            if(bytes < 0) throw CapabilityUnavailable("可用内存无效")
            val order = BigDecimal(bytes).compareTo(ApplicationServices.memoryBytes(plan.text("value"), plan.text("unit")))
            when(plan.text("compare")) { "EQ" -> order == 0; "NE" -> order != 0; "GT" -> order > 0; "GE" -> order >= 0; "LT" -> order < 0; "LE" -> order <= 0; else -> error("未知比较") }
        }
        ApplicationServices.SERVICE_RUNNING -> {
            val state = sample as Services
            if(!state.complete) throw CapabilityUnavailable("服务或进程快照超过预算，无法完整判断")
            val live = state.processes.filter { it.pid > 0 }.map { it.uid to it.pid }.toSet()
            val running = state.services.filter { !it.restarting && it.uid / 100000 == user && (it.uid to it.pid) in live }.map { it.component.flattened }.toSet()
            combine(plan, ApplicationServices.lines(plan.text("components"))) { ApplicationServices.component(it).flattened in running }
        }
        ApplicationServices.WINDOW_FOCUS -> {
            val window = sample as Window
            combine(plan, ApplicationServices.packages(plan)) { window.user == user && window.packageName == it }
        }
        ApplicationServices.ACTIVITY_VISIBLE -> {
            val state = sample as Activities
            val visible = state.values.filter { it.user == user && it.display == state.display && it.visible }.map { it.component.flattened }.toSet()
            combine(plan, ApplicationServices.lines(plan.text("components"))) { ApplicationServices.component(it).flattened in visible }
        }
        else -> error("不是应用状态条件")
    }
}

/** Accessed on the module's bounded focus lane, including callback and retirement work. */
class AudioFocusOwners(private val port: Port) : AutoCloseable {
    fun interface Port { fun acquire(onPermanentLoss: () -> Unit): AutoCloseable? }
    private data class Key(val persistent: Boolean, val identity: Any, val id: String)
    private data class Owner(val command: String, val origin: Any?)
    private val owners = LinkedHashMap<Key, Owner>()
    private var handle: AutoCloseable? = null
    private var generation = 0L
    private var focusValid = false
    private var pendingLoss = false
    private var acquiring = false
    private var closed = false
    val size: Int get() = owners.size
    val empty: Boolean get() = owners.isEmpty() && handle == null
    fun request(id: String, persistent: Boolean, identity: Any, command: String, origin: Any? = null): AutoCloseable? {
        check(!closed) { "音频焦点 owner 已退出" }
        require(!persistent || command.isNotBlank()) { "跨指令焦点需要已发布指令身份" }
        // A failed abandon after LOSS is a cleanup obligation, never a reusable focus grant.
        if(handle != null && !focusValid) { handle!!.close(); handle = null; owners.clear(); generation++ }
        val key = Key(persistent, if(persistent) this else identity, id)
        val previous = owners[key]
        // A persistent identifier belongs to its first successful source command. Another
        // command requesting it is a no-op; a newer revision of that source replaces its lease.
        if(persistent && previous?.command == command && previous.origin != origin) releaseKey(key)
        if(key in owners) return null // idempotent, no duplicate execution close registration
        require(owners.size < 128) { "音频焦点持有数超出预算" }
        if(handle == null) {
            val epoch = ++generation
            acquiring = true; pendingLoss = false
            try {
                handle = port.acquire { if(epoch == generation) {
                    if(acquiring) pendingLoss = true else lost()
                } } ?: throw CapabilityUnavailable("系统拒绝申请音频焦点")
            } finally { acquiring = false }
            if(pendingLoss) { lost(); throw CapabilityUnavailable("申请期间已永久失去音频焦点") }
            focusValid = true
        }
        val owner = Owner(command, origin)
        owners[key] = owner
        return AutoCloseable { if(owners[key] === owner) releaseKey(key) }
    }
    private fun releaseKey(key: Key) {
        if(key !in owners) return
        if(owners.size == 1) { focusValid = false; handle?.close(); handle = null; generation++ }
        owners.remove(key)
    }
    fun release(id: String, persistent: Boolean, identity: Any): Int {
        val keys = owners.keys.filter { it.id == id && it.persistent == persistent && (persistent || it.identity === identity) }
        keys.forEach(::releaseKey)
        if(owners.isEmpty() && handle != null) { handle!!.close(); handle = null; focusValid = false; generation++ }
        return keys.size
    }
    fun executionEnded(identity: Any) {
        releaseKeys(owners.keys.filter { !it.persistent && it.identity === identity })
    }
    fun invalidateChanged(current: (String) -> Any?) {
        val invalid = owners.values.filter { it.origin != null }.filter { current(it.command) != it.origin }.map { it.command }.toSet()
        changed(invalid)
    }
    fun changed(commands: Set<String>) {
        releaseKeys(owners.filter { it.key.persistent && it.value.command in commands }.keys.toList())
    }
    private fun releaseKeys(keys: List<Key>) {
        var error: Throwable? = null
        keys.forEach {
            try { releaseKey(it) } catch(t: Throwable) { if(error == null) error = t else error!!.addSuppressed(t) }
        }
        error?.let { throw it }
    }
    private fun lost() {
        // Logical holdings are invalid after permanent LOSS; retain the platform handle on cleanup failure.
        focusValid = false; generation++; owners.clear()
        handle?.close(); handle = null
    }
    override fun close() {
        closed = true; focusValid = false; generation++
        handle?.close(); handle = null; owners.clear()
    }
}
