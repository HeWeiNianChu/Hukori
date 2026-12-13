package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One controller per user. State locks never cover platform calls; each physical display is ordered. */
class ScreenControlManager(private val port: ScreenPowerPort) : AutoCloseable {
    private class Slot(var display: DeviceDisplay) {
        val operation = ReentrantLock(true)
        var connected = true
        var enabled = false
        var desired = false
        var generation = 0L
        var pending = false
        var errors = emptyMap<String,String>()
    }
    private val slots = LinkedHashMap<String,Slot>()
    private class Topology(val mainOnly: Boolean) {
        val preparation = ReentrantLock()
        var initialized = false
        var ids = emptySet<String>()
        var failure: String? = null
        var revision = 0L
    }
    private val main = Topology(true)
    private val all = Topology(false)
    private val lifecycle = java.util.concurrent.locks.ReentrantReadWriteLock(true)
    private var closing = false
    private var closed = false
    init {
        try { port.observeDisplays() }
        catch(t:Throwable) { runCatching { port.close() }.onFailure(t::addSuppressed);throw t }
    }

    fun control(selection: DisplaySelection, operation: ScreenOperation, token: RunToken = RunToken()): String {
        selection.validate()
        token.interruptibleWait {
            if(!lifecycle.readLock().tryLock(token.remainingWaitNanos(),TimeUnit.NANOSECONDS)) throw DeadlineExceeded()
        }
        try {
            if(operation!=ScreenOperation.DISABLE || selection.scope!=DisplayScope.ALL) prepare(selection,token)
            val targets=synchronized(this) {
                checkOpen()
                if(operation==ScreenOperation.DISABLE && selection.scope==DisplayScope.ALL) slots.values.toList()
                else { requireTopology(selection); slots.values.filter { eligible(it,selection) }.also { selected ->
                    requireTargets(selection,selected.size)
                    if(operation==ScreenOperation.ENABLE && selected.any { port.sleeping(it.display.id) })
                        throw CapabilityUnavailable("屏幕正在休眠，请在唤醒后开启息屏运行")
                } }
            }
            if(operation==ScreenOperation.ENABLE) {
                val unprepared=synchronized(this) { targets.filter { !it.enabled || it.errors.isNotEmpty() || port.failure(it.display.id)!=null }.map { it.display } }
                if(unprepared.isNotEmpty())port.prepareControl(unprepared)
                token.check()
            }
            for(slot in targets) {
                token.interruptibleWait {
                    if(!slot.operation.tryLock(token.remainingWaitNanos(),TimeUnit.NANOSECONDS)) throw DeadlineExceeded()
                }
                try {
                    token.check()
                    synchronized(this) {
                        checkOpen()
                        if(operation==ScreenOperation.ENABLE) {
                            requireTopology(selection)
                            if(!eligible(slot,selection) || port.disconnected(slot.display.id)) throw CapabilityUnavailable("目标屏幕已变化")
                            if(port.sleeping(slot.display.id)) throw CapabilityUnavailable("屏幕正在休眠，请在唤醒后开启息屏运行")
                        }
                    }
                    update(slot,operation==ScreenOperation.ENABLE)
                    synchronized(this) { checkOpen(); requireHealthy(slot) }
                } finally { slot.operation.unlock() }
            }
            token.check()
            return if(operation==ScreenOperation.ENABLE) "已开启息屏运行" else "已关闭息屏运行"
        } finally { lifecycle.readLock().unlock() }
    }

    /** Event delivery failure invalidates cached topology without doing platform work. */
    @Synchronized fun invalidateTopology(reason:String) {
        if(!closed) for(scope in arrayOf(main,all)) { scope.revision++; if(scope.initialized)scope.failure=reason }
    }

    private fun scope(selection:DisplaySelection) = if(selection.scope==DisplayScope.MAIN) main else all
    private fun prepare(selection:DisplaySelection,token:RunToken) {
        val target=scope(selection)
        if(synchronized(this) { checkOpen();target.initialized })return
        token.withExecutionLock(target.preparation) {
            if(!synchronized(this) { target.initialized })refresh(target,token)
        }
    }
    fun refresh() {
        val targets=synchronized(this) {
            if(closing || closed)return
            // Record the real event even when the first snapshot has not been published yet.
            arrayOf(main,all).filter { target -> target.revision++;target.initialized }
        }
        for(target in targets)
            target.preparation.withLock { refresh(target) }
    }
    private fun refresh(target:Topology,token:RunToken?=null) {
        if(token==null)lifecycle.readLock().lock() else token.interruptibleWait {
            if(!lifecycle.readLock().tryLock(token.remainingWaitNanos(),TimeUnit.NANOSECONDS))throw DeadlineExceeded()
        }
        try {
            val ticket=synchronized(this) { if(closing || closed)return;target.revision }
            val found=try { port.displays(target.mainOnly).also { require(it.size<=128 && it.map { d -> d.id }.toSet().size==it.size) { "物理显示列表不唯一或超出预算" } } } catch(e:Exception) {
                val existing=synchronized(this) {
                    target.initialized=true;target.failure="显示列表不可用：${e.message}"
                    slots.values.filter { it.display.id in target.ids && (target.mainOnly || !validMain(it)) }
                }
                existing.forEach { slot -> slot.operation.withLock { update(slot,false,restoreWhenMissing=true) } }
                return
            }
            val available=found.associateBy { it.id }
            val existing=synchronized(this) {
                target.initialized=true
                // A late initial snapshot cannot hide a newer event. The next real request
                // may prepare a fresh snapshot; no timer or background retry is needed.
                if(ticket!=target.revision) { target.initialized=false;target.failure="显示来源已变化，请重新执行";return }
                val previous=target.ids
                target.ids=available.keys;target.failure=null
                found.forEach { slots.getOrPut(it.id) { Slot(it) } }
                slots.values.filter { it.display.id in previous || it.display.id in available }.mapNotNull { slot ->
                    val next=available[slot.display.id]
                    if(next==null && !target.mainOnly && validMain(slot))return@mapNotNull null
                    val changed=slot.connected!=(next!=null) || next!=null && slot.display!=next
                    if(changed)slot.generation++
                    slot.connected=next!=null
                    if(next!=null)slot.display=next else slot.desired=false
                    if(port.disconnected(slot.display.id))slot.desired=false
                    if(changed || port.disconnected(slot.display.id) || slot.errors.isNotEmpty())slot else null
                }
            }
            existing.forEach { slot -> slot.operation.withLock {
                val desired=synchronized(this) { slot.desired && slot.connected }
                update(slot,desired,force=true)
            } }
            synchronized(this) { slots.entries.removeAll { !it.value.connected && it.value.errors.isEmpty() } }
        } finally { lifecycle.readLock().unlock() }
    }

    /** The power callback invalidates the override before posting this bounded cleanup. */
    fun systemSleep(groupId: Int) {
        lifecycle.readLock().lock()
        try {
            val targets=synchronized(this) {
                if(closing || closed)return
                slots.values.filter { it.display.groupId==groupId || port.sleeping(it.display.id) }
            }
            targets.forEach { slot -> slot.operation.withLock { update(slot,false) } }
        } finally { lifecycle.readLock().unlock() }
    }

    /** Caller holds only this display's ordering lock (and a shared lifecycle use). */
    private fun update(slot:Slot, enabled:Boolean, force:Boolean=false, restoreWhenMissing:Boolean=false) {
        val display:DeviceDisplay
        val connected:Boolean
        val generation:Long
        synchronized(this) {
            slot.desired=enabled
            if(!force && slot.enabled==enabled && slot.errors.isEmpty() && port.failure(slot.display.id)==null)return
            // Refresh of an untouched OFF display requires no platform work.
            if(force && !enabled && !slot.enabled && slot.errors.isEmpty() && port.failure(slot.display.id)==null)return
            slot.pending=true
            display=slot.display;connected=slot.connected || restoreWhenMissing;generation=slot.generation
        }
        val errors=try { port.apply(display,enabled,connected) }
        catch(e:Exception) { mapOf("backend" to (e.message ?: "显示控制失败"),"restore" to "显示控制未能确认恢复") }
        synchronized(this) {
            if(slot.generation==generation) {
                slot.errors=errors
                if(errors.isEmpty())slot.enabled=enabled
            } else slot.errors=errors + ("backend" to "显示目标已变化，等待更新完成")
            slot.pending=false
        }
    }
    private fun checkOpen() {
        check(!closed)
        if(closing)throw CapabilityUnavailable("显示控制正在恢复或恢复未完成")
    }
    private fun requireTopology(selection:DisplaySelection) { scope(selection).failure?.let { throw CapabilityUnavailable(it) } }
    private fun validMain(slot:Slot) = main.initialized && main.failure==null && slot.display.id in main.ids
    private fun eligible(slot:Slot,selection:DisplaySelection) = slot.connected && slot.display.id in scope(selection).ids && selection.includes(slot.display)
    private fun requireTargets(selection:DisplaySelection,count:Int) {
        if(count==0)throw CapabilityUnavailable("没有可用的目标屏幕")
        if(selection.scope==DisplayScope.SELECTED && count!=selection.ids.size)throw CapabilityUnavailable("所选屏幕包含离线目标")
    }
    private fun requireHealthy(slot:Slot) {
        if(port.disconnected(slot.display.id))throw CapabilityUnavailable("目标屏幕已断开")
        if(slot.pending)throw CapabilityUnavailable("屏幕控制结果尚未确认")
        (slot.errors["restore"] ?: slot.errors["backend"] ?: slot.errors[slot.display.id] ?: port.failure(slot.display.id))
            ?.let { throw CapabilityUnavailable(it) }
    }

    /** Cached topology, flags and state only. No platform enumeration or waiting for an action. */
    fun matches(selection:DisplaySelection,state:ScreenRunState,mode:ScreenMatchMode,token:RunToken=RunToken()):Boolean {
        selection.validate()
        prepare(selection,token)
        return synchronized(this) {
        checkOpen();requireTopology(selection)
        var count=0;var matched=0
        for(slot in slots.values)if(eligible(slot,selection)) {
            count++;requireHealthy(slot)
            val on=slot.enabled && !port.sleeping(slot.display.id)
            if(on==(state==ScreenRunState.ON))matched++
        }
        requireTargets(selection,count)
        if(mode==ScreenMatchMode.ALL)matched==count else matched>0
        }
    }
    /** Read only the already-owned main-panel override; never prepare displays or hooks. */
    @Synchronized fun mainPanelOverride(): Boolean {
        checkOpen()
        val targets = slots.values.filter { it.display.primary }
        if (targets.size > 1) throw CapabilityUnavailable("主屏控制归属不唯一")
        val slot = targets.singleOrNull() ?: return false
        if (!validMain(slot)) {
            (main.failure ?: all.failure)?.let { throw CapabilityUnavailable(it) }
        }
        requireHealthy(slot)
        return slot.enabled && !port.sleeping(slot.display.id)
    }
    @Synchronized fun states():Map<String,ScreenRunState> = buildMap {
        if(!closing && !closed)for(slot in slots.values) {
            if(!validMain(slot) && (!all.initialized || all.failure!=null || slot.display.id !in all.ids))continue
            if(slot.connected && !slot.pending && !port.disconnected(slot.display.id) && slot.errors.isEmpty() && port.failure(slot.display.id)==null)
                put(slot.display.id,if(slot.enabled && !port.sleeping(slot.display.id)) ScreenRunState.ON else ScreenRunState.OFF)
        }
    }
    @Synchronized fun failures():Map<String,String> = slots.values.flatMap { it.errors.entries }.associate { it.toPair() } + port.failures() +
        (main.failure?.let { mapOf("display:MAIN" to it) } ?: emptyMap()) +
        (all.failure?.let { mapOf("display:ALL" to it) } ?: emptyMap()) +
        (if(closing && !closed)mapOf("restore" to "显示控制正在恢复或恢复未完成")else emptyMap())

    override fun close() {
        synchronized(this) { if(closed)return;closing=true }
        // In-flight platform calls retain their owner until actual return. Cached reads fail immediately.
        lifecycle.writeLock().withLock {
            if(synchronized(this) { closed })return
            port.close() // failure retains the port and closing state for an explicit retry
            synchronized(this) { slots.clear();closed=true }
        }
    }
}
