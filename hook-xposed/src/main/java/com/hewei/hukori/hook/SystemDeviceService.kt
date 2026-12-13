package com.hewei.hukori.hook

import android.content.Context
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class SystemDeviceService(private val context: Context, loader: ClassLoader,
    private val user: () -> Int, private val install: (Method,String,XposedInterface.Hooker) -> AutoCloseable,
    private val post: (() -> Unit) -> Unit) : AutoCloseable {
    private val access = SystemDeviceAccess(context,loader)
    private val touch = SystemTouchReader(access,user)
    val panel = SystemPanelObserver(context, PanelDisplayAccess(context, loader), install)
    private val lock=Any()
    // Only first initialization / retirement share this gate. Cached reads never acquire it.
    private val lifecycle=ReentrantLock()
    private val uses=AtomicInteger()
    private val events=java.util.concurrent.ThreadPoolExecutor(2,2,15,java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue(32),{ task -> Thread(task,"hukori-device-events").apply { isDaemon=true } }).apply { allowCoreThreadTimeOut(true) }
    @Volatile private var eventFailure:String?=null
    private var manager: ScreenControlManager? = null
    private var failedInitialization: ScreenPowerPort? = null
    private var selectedUser = -1
    private var generation=0L
    @Volatile private var closed = false
    @Volatile private var retiring = false
    private fun guard(token:RunToken) {
        token.check();check(!closed)
        if(retiring)throw CapabilityUnavailable("设备原生能力正在重载")
        if(token.executionScope>=0 && token.executionScope!=user().toLong())throw CancellationException("执行用户已切换")
    }
    fun register(handlers: CapabilityHandlers) = DeviceRuntime(::withScreens,touch,::guard).register(handlers)
    private fun withScreens(token: RunToken, operation: (ScreenControlManager) -> Any?): Any? {
        uses.incrementAndGet()
        try {
            guard(token)
            val current=screens(token)
            val result=operation(current)
            guard(token)
            synchronized(lock) { if(manager!==current || selectedUser!=user())throw CancellationException("显示控制来源已变化") }
            return result
        } finally { uses.decrementAndGet() }
    }
    private fun changed(current: Int, epoch: Long, group: Int? = null) {
        // The module's shared control queue only admits this bounded job. Platform refresh and
        // restore execute separately, so a slow display cannot stall unrelated module events.
        uses.incrementAndGet()
        try {
            events.execute {
                try {
                    val target=synchronized(lock) { manager?.takeIf { !closed && !retiring && generation==epoch && selectedUser==current && current==user() } }
                    if(group==null)target?.refresh()else target?.systemSleep(group)
                    if(target!=null)eventFailure=null
                } catch(t:Throwable) { invalidate(current,epoch,t.message ?: t.javaClass.simpleName) }
                finally { uses.decrementAndGet() }
            }
        } catch(t:java.util.concurrent.RejectedExecutionException) {
            uses.decrementAndGet();invalidate(current,epoch,"显示事件队列不可用")
            throw t
        }
    }
    private fun invalidate(current:Int,epoch:Long,reason:String) {
        val target=synchronized(lock) { manager?.takeIf { generation==epoch && selectedUser==current } }
        if(target!=null) { eventFailure=reason;target.invalidateTopology(reason) }
    }
    private fun screens(token:RunToken):ScreenControlManager {
        synchronized(lock) { manager?.takeIf { selectedUser==user() }?.let { return it } }
        return token.withExecutionLock(lifecycle) {
            guard(token)
            synchronized(lock) { manager?.takeIf { selectedUser==user() }?.let { return@withExecutionLock it } }
            resetUserLocked()
            val current=user()
            val epoch=synchronized(lock) { ++generation }
            val port=SystemScreenPower(context,access,install,panel,post,{changed(current,epoch)},{group -> changed(current,epoch,group)})
            val created=try { ScreenControlManager(port) } catch(t:Throwable) {
                synchronized(lock) { failedInitialization=port }
                throw t
            }
            val publish=synchronized(lock) {
                if(closed || retiring || current!=user() || epoch!=generation)false
                else { manager=created;selectedUser=current;true }
            }
            if(!publish) {
                synchronized(lock) { manager=created;selectedUser=-1 }
                created.close()
                synchronized(lock) { if(manager===created)manager=null }
                throw CancellationException("显示控制来源已变化")
            }
            created
        }
    }
    fun mainPanelOverride(expectedUser: Int): Boolean {
        val snapshot = synchronized(lock) {
            if (closed || retiring || failedInitialization != null || expectedUser != user())
                throw CapabilityUnavailable("主屏控制来源正在切换或恢复")
            eventFailure?.let { throw CapabilityUnavailable(it) }
            if (manager != null && selectedUser != expectedUser) throw CapabilityUnavailable("主屏控制用户正在切换")
            manager to generation
        }
        val result = snapshot.first?.mainPanelOverride() ?: false
        synchronized(lock) {
            if (snapshot.first !== manager || snapshot.second != generation || expectedUser != user() || closed || retiring)
                throw CapabilityUnavailable("主屏控制来源已变化")
        }
        return result
    }
    fun state(): DeviceCapabilityState {
        val errors = LinkedHashMap<String,String>()
        val displays = try { access.displays() } catch(e: Exception) {
            errors["display:ALL"]=unwrapDeviceFailure(e).message ?: "完整显示列表不可用"
            try { access.displays(true) } catch(main:Exception) {
                errors["display:MAIN"]=unwrapDeviceFailure(main).message ?: "主屏不可用";emptyList()
            }
        }
        // A source's preparation failure cannot disable the other source or screen conditions.
        runCatching { access.prepareDispatched() }.onFailure { errors[TouchSource.DISPATCHED.name]=unwrapDeviceFailure(it).message ?: "系统分发触摸接口不可用" }
        runCatching { access.prepareRaw() }.onFailure { errors[TouchSource.RAW_DEVICE.name]=unwrapDeviceFailure(it).message ?: "原始触摸接口不可用" }
        val current=synchronized(lock) { manager?.takeIf { selectedUser==user() } }
        val retained=synchronized(lock) { manager }
        errors.putAll(retained?.failures().orEmpty())
        eventFailure?.let { errors["deviceEvents"]=it }
        if(synchronized(lock) { failedInitialization!=null })errors["restore"]="显示控制初始化失败，等待显式清理"
        return DeviceCapabilityState(displays,current?.states().orEmpty(),errors)
    }
    fun prepareReload() {
        retiring=true
        try { resetUser() } catch(e:Exception) { retiring=false;throw e }
    }
    fun cancelReload() { retiring=false }
    fun isIdle(): Boolean = uses.get()==0 && touch.isIdle() && !lifecycle.isLocked &&
        synchronized(lock) { failedInitialization==null && (manager==null || selectedUser>=0) }
    fun switchUser(change:()->Unit)=lifecycle.withLock { try { resetUserLocked() } finally { change() } }
    fun resetUser()=lifecycle.withLock { resetUserLocked() }
    private fun resetUserLocked() {
        val old=synchronized(lock) { generation++;selectedUser=-1;manager }
        val failed=synchronized(lock) { failedInitialization }
        var error:Throwable?=null
        try { old?.close();synchronized(lock) { if(manager===old)manager=null } } catch(t:Throwable) { error=t }
        try { failed?.close();synchronized(lock) { if(failedInitialization===failed)failedInitialization=null } }
        catch(t:Throwable) { if(error==null)error=t else error.addSuppressed(t) }
        error?.let { throw it }
    }
    override fun close(): Unit = lifecycle.withLock {
        if(closed)return
        retiring=true
        var failure:Throwable?=null
        fun attempt(block:()->Unit) { try { block() } catch(t:Throwable) { if(failure==null)failure=t else if(failure!==t)failure!!.addSuppressed(t) } }
        attempt { resetUserLocked() }
        // A failed panel restore still borrows the transform/observer. Independent work can retire.
        if(synchronized(lock) { manager==null && failedInitialization==null })attempt { panel.close() }
        attempt { touch.close() }
        if(touch.isIdle())attempt { access.close() }
        attempt { events.shutdown() }
        attempt { check(events.awaitTermination(2,java.util.concurrent.TimeUnit.SECONDS)) { "显示事件仍在结束" } }
        failure?.let { throw it }
        closed=true
    }
}
