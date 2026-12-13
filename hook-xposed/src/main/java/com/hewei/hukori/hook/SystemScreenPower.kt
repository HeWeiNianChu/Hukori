package com.hewei.hukori.hook

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class SystemScreenPower(context: Context, private val access: SystemDeviceAccess,
    private val install: (Method, String, XposedInterface.Hooker) -> AutoCloseable,
    private val panel: SystemPanelObserver, private val post: (() -> Unit) -> Unit, private val topologyChanged: () -> Unit, private val systemSleep: (Int) -> Unit) : ScreenPowerPort {
    private class Control(val display: DeviceDisplay, val token: IBinder) {
        val modes = PanelPowerState()
        @Volatile var failure: String? = null
        @Volatile var disconnected = false
    }
    private val byToken = ConcurrentHashMap<IBinder, Control>()
    private val byId = ConcurrentHashMap<String, Control>()
    private val bypass = ThreadLocal.withInitial { false }
    private val hooks = ArrayList<AutoCloseable>()
    private val pendingGroups = ConcurrentHashMap.newKeySet<Int>()
    private val updatePending = AtomicBoolean()
    private var watching = false
    @Volatile private var closed = false
    private val dm = context.getSystemService(DisplayManager::class.java)
    private val sleep by lazy { HukoriScreenSleep(access.outer(access.local("android.os.PowerManagerInternal"),HukoriWakefulnessContracts.POWER),access::groupId) }
    private val wakefulness by lazy {
        val methods=access.sources.services(HukoriWakefulnessContracts.queries(sleep.profile))
        methods.getValue(when(sleep.profile) {
            HukoriWakefulnessProfile.GROUP->HukoriWakefulnessContracts.groupCaller
            HukoriWakefulnessProfile.MAPPER->HukoriWakefulnessContracts.mapper
            HukoriWakefulnessProfile.SINGLE->HukoriWakefulnessContracts.single
        })
    }
    private val listener = object: DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = changed()
        override fun onDisplayRemoved(id: Int) {
            // Preserve removal even if an add is coalesced into the same topology refresh.
            byId.values.forEach { state -> if(state.display.logicalId==id) {
                state.disconnected=true;state.modes.stopOverriding();state.failure="目标屏幕已断开"
            } }
            changed()
        }
        override fun onDisplayChanged(id: Int) = changed()
    }
    private fun changed() { if(updatePending.compareAndSet(false,true)) try {
        post { updatePending.set(false); if(!closed) topologyChanged() }
    } catch(t:Throwable) { updatePending.set(false);throw t } }
    override fun displays(): List<DeviceDisplay> = deviceCall { access.displays() }
    override fun displays(mainOnly:Boolean):List<DeviceDisplay> = deviceCall { access.displays(mainOnly) }
    override fun prepareControl(displays:List<DeviceDisplay>) = deviceCall {
        wakefulness;access.setPower
        for(display in displays) {
            if(disconnected(display.id))throw CapabilityUnavailable("目标屏幕已变化，等待拓扑更新")
            val group=sleep.group(display)
            sleep.requireInteractive(group)
            access.token(display.physicalId)
            if(access.powerMode(display.logicalId)!=2)throw CapabilityUnavailable("屏幕正在休眠，请在唤醒后开启息屏运行")
        }
    }
    override fun observeDisplays() = deviceCall {
        if(!watching) { watching=true;dm.registerDisplayListener(listener,access.uiHandler) }
    }
    private val powerTransform = SystemPanelObserver.Transform { token, requested, proceed ->
        val state = if (bypass.get() == true) null else byToken[token]?.takeUnless { it.disconnected }
        if (state == null) proceed(requested) else state.modes.systemRequest(requested) { effective ->
            try { proceed(effective).also { state.failure = null } }
            catch (t: Throwable) { state.failure = t.javaClass.simpleName; throw t }
        }
    }
    private val lifecycle = java.util.concurrent.locks.ReentrantReadWriteLock()
    @Volatile private var hooksReady = false
    private fun startHooks() {
        if(hooksReady) return
        check(hooks.isEmpty()) { "先前显示 Hook 尚未完成清理" }
        try {
            val method=wakefulness
            val source=sleep
            panel.start(requireMain=false)
            panel.transform = powerTransform
            hooks += install(method,"hukori.device.screen.sleep",XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                runCatching {
                    val args=listOf(chain.getArg(0),if(source.profile==HukoriWakefulnessProfile.MAPPER)chain.getArg(1) else null)
                    val id=source.committed(chain.thisObject,args,result) ?: return@runCatching
                    var affected = false
                    byToken.values.forEach { state -> if(state.display.groupId == id) {
                        state.modes.systemSleep(); affected = true
                    } }
                    if(affected && pendingGroups.add(id)) try { post { if(!closed) systemSleep(id) } }
                    catch(t:Throwable) { pendingGroups.remove(id);throw t }
                }.onFailure { failure -> byToken.values.forEach {
                    // A failed observation must never prevent the system's own sleep request.
                    it.modes.systemSleep();it.failure = "系统休眠处理失败：${failure.javaClass.simpleName}"
                } }
                result
            })
            hooksReady = true
        } catch(t: Throwable) { runCatching { stopHooks() }.onFailure(t::addSuppressed); throw t }
    }
    private fun setMode(state: Control, mode: Int) {
        bypass.set(true)
        try { access.setPower.invoke(null,state.token,mode); state.failure = null }
        catch(t: Exception) { state.failure = unwrapDeviceFailure(t).message ?: "面板电源设置失败"; throw t }
        finally { bypass.remove() }
    }
    private fun release(state: Control, restore: Boolean) {
        state.modes.stopOverriding()
        if(restore) {
            // Retirement may already have closed callback admission. Never replay ON over a
            // confirmed system sleep merely because its callback could no longer enter.
            if(!state.modes.systemSleeping && sleep.sleeping(state.display.groupId))state.modes.systemSleep()
            state.modes.restore { setMode(state,it) }
        }
    }
    override fun apply(display: DeviceDisplay, enabled: Boolean, connected: Boolean): Map<String,String> = deviceCall {
        val read = lifecycle.readLock()
        val write = lifecycle.writeLock()
        read.lock()
        if(enabled && !hooksReady) {
            read.unlock()
            write.lock()
            try { check(!closed);startHooks();read.lock() }
            finally { write.unlock() }
        }
        try {
            check(!closed)
            val problems = LinkedHashMap<String,String>()
            val id = display.id
            val old = byId[id]
            if(!enabled) {
                if(old != null) {
                    try { release(old,connected && !old.disconnected);byToken.remove(old.token,old);byId.remove(id,old) }
                    catch(e: Exception) { problems["restore"] = "屏幕恢复未完成：${unwrapDeviceFailure(e).message}" }
                }
                pendingGroups.removeAll { group -> byId.values.none { it.display.groupId==group } }
                return@deviceCall problems
            }
            var state: Control? = null
            try {
                val group=sleep.group(display)
                if(group in pendingGroups) throw CapabilityUnavailable("系统休眠正在解除息屏运行")
                val token = access.token(display.physicalId)
                if(old?.disconnected==true)throw CapabilityUnavailable("目标屏幕已断开，请等待拓扑更新后重新开启")
                if(old != null && (old.token != token || old.display.logicalId != display.logicalId || old.display.groupId != group)) {
                    release(old,old.token == token);byToken.remove(old.token,old);byId.remove(id,old)
                }
                state = byId[id] ?: Control(display.copy(groupId=group),token).also { byId[id] = it;byToken[token] = it }
                val control = state
                if(!control.modes.overriding || control.failure != null) {
                    // Install the slot before reading the initial state so an intervening system request wins.
                    val initialMode = access.powerMode(display.logicalId)
                    sleep.requireInteractive(group)
                    if(initialMode != 2) throw CapabilityUnavailable("屏幕正在休眠，请在唤醒后开启息屏运行")
                    control.modes.forceOff(initialMode) { setMode(control,it) }
                    if(control.modes.systemSleeping) throw CapabilityUnavailable("息屏运行已因系统休眠关闭")
                    control.failure?.let { throw CapabilityUnavailable(it) }
                }
            } catch(e: Exception) {
                problems[id] = unwrapDeviceFailure(e).message ?: "屏幕控制失败"
                state?.let { control ->
                    runCatching { release(control,true) }.onFailure { problems["restore"] = "屏幕恢复未完成：${unwrapDeviceFailure(it).message}" }
                    control.failure = problems[id]
                }
            }
            problems
        } finally {
            read.unlock()
            // Do not queue behind another display's platform call solely to retire shared hooks.
            // The last active caller retries this once on its own real completion.
            if(byId.isEmpty() && write.tryLock()) try {
                if(byId.isEmpty()) { stopHooks();pendingGroups.clear() }
            } finally { write.unlock() }
        }
    }
    override fun failure(id: String): String? = byId[id]?.failure
    override fun failures(): Map<String,String> = byToken.values.mapNotNull { state -> state.failure?.let { state.display.id to it } }.toMap()
    override fun sleeping(id: String): Boolean = byId[id]?.modes?.systemSleeping == true
    override fun disconnected(id:String):Boolean=byId[id]?.disconnected==true
    private fun stopHooks() {
        hooksReady = false
        if (panel.transform === powerTransform) panel.transform = null
        // Retain failed handles so close/retry cannot silently strand an installed hook.
        var failure: Exception? = null
        hooks.toList().asReversed().forEach { handle -> try { handle.close(); hooks.remove(handle) } catch(e: Exception) { failure = e } }
        failure?.let { throw it }
    }
    override fun close() {
        val write=lifecycle.writeLock()
        write.lock()
        try {
            if(closed)return
            var failure:Throwable?=null
            byId.values.toList().forEach { state ->
                try { release(state,!state.disconnected);byToken.remove(state.token,state);byId.remove(state.display.id,state) }
                catch(t:Throwable) { if(failure==null)failure=t else failure!!.addSuppressed(t) }
            }
            // Do not drop the request transform while a panel restore still needs its owner.
            if(byId.isEmpty())try { stopHooks();pendingGroups.clear() } catch(t:Throwable) {
                if(failure==null)failure=t else failure!!.addSuppressed(t)
            }
            try { if(watching) { dm.unregisterDisplayListener(listener);watching=false } }
            catch(t:Throwable) { if(failure==null)failure=t else failure!!.addSuppressed(t) }
            failure?.let { throw it }
            closed=true
        } finally { write.unlock() }
    }
}
