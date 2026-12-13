package com.hewei.hukori.hook

import android.os.SystemClock
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.util.concurrent.*

internal interface HukoriTouchAccess {
    val ui:DeviceQueryDispatcher
    fun prepareDispatched()
    fun prepareRaw()
    fun selected(selection:DisplaySelection):HukoriTouchTargets
    fun validateSelection(targets:HukoriTouchTargets) {}
    fun validateRawSelection(targets:HukoriTouchTargets)=validateSelection(targets)
    fun touchMillis(displays:List<DeviceDisplay>):Long
    fun rawRecords():List<RawTouchSnapshot.Record>
}

internal class SystemTouchReader(private val access:HukoriTouchAccess,private val user:()->Int,
    private val uptime:()->Long=SystemClock::uptimeMillis):TouchIdleReader,AutoCloseable {
    private val lock=Any()
    private var closed=false
    private var rawWorker:ThreadPoolExecutor?=null
    private var uiPreparation:ThreadPoolExecutor?=null
    private val inWorker=ThreadLocal<Boolean>()
    private val pendingRaw=HashSet<OwnedDeviceQuery<Long>>()
    private val pendingUi=HashSet<PreparedDeviceQuery<Long>>()
    private fun worker(name:String)=ThreadPoolExecutor(0,1,30,TimeUnit.SECONDS,ArrayBlockingQueue(8),{ work ->
        Thread({ inWorker.set(true);try { work.run() } finally { inWorker.remove() } },name).apply { isDaemon=true }
    })
    fun isIdle():Boolean=synchronized(lock) {
        pendingRaw.isEmpty() && pendingUi.isEmpty() && (rawWorker?.activeCount ?: 0)==0 && (uiPreparation?.activeCount ?: 0)==0
    }
    override fun readMillis(spec:TouchIdleSpec,token:RunToken):Long=deviceCall {
        token.check();val selectedUser=user()
        fun guard() {
            token.check()
            if(user()!=selectedUser || token.executionScope>=0 && token.executionScope!=selectedUser.toLong())
                throw CancellationException("执行用户已切换")
        }
        guard()
        if(spec.source==TouchSource.DISPATCHED) {
            val dispatcher=access.ui
            if(dispatcher.isCurrentThread())throw CapabilityUnavailable("不能在系统 UI 线程等待触摸查询")
            val query=PreparedDeviceQuery({
                guard();access.prepareDispatched()
                val targets=access.selected(spec.displays)
                val read:()->Long={ guard();access.validateSelection(targets);access.touchMillis(targets.displays) };read
            },dispatcher) { q -> synchronized(lock) { pendingUi.remove(q) } }
            val executor=synchronized(lock) {
                check(!closed)
                if(pendingUi.size>=8)throw CapabilityUnavailable("系统触摸查询队列已满")
                (uiPreparation ?: worker("hukori-touch-prepare").also { uiPreparation=it }).also { pendingUi.add(query) }
            }
            try {
                try { executor.execute(query) } catch(_:RejectedExecutionException) { throw CapabilityUnavailable("系统触摸查询队列不可用") }
                await(query.future,token).also { guard() }
            } finally { query.cancel { executor.remove(it) } }
        } else {
            val query=OwnedDeviceQuery({
                guard();access.prepareRaw()
                val targets=access.selected(spec.displays)
                guard();access.validateRawSelection(targets)
                val records=access.rawRecords()
                guard();access.validateRawSelection(targets)
                RawTouchSnapshot.idleMillis(records,targets.displays.map { requireNotNull(it.logicalId) }.toSet(),uptime())
            }) { q -> synchronized(lock) { pendingRaw.remove(q) } }
            val executor=synchronized(lock) {
                check(!closed)
                if(pendingRaw.size>=9)throw CapabilityUnavailable("原始触摸查询队列已满")
                (rawWorker ?: worker("hukori-input-snapshot").also { rawWorker=it }).also { pendingRaw.add(query) }
            }
            try {
                try { executor.execute(query) } catch(_:RejectedExecutionException) { throw CapabilityUnavailable("原始触摸查询队列已满") }
                await(query.future,token).also { guard() }
            } finally { executor.remove(query);query.cancelQueued() }
        }
    }
    private fun <T> await(task:Future<T>,token:RunToken):T {
        try { return token.awaitCompletion(task,TimeUnit.SECONDS.toNanos(2)) }
        catch(_:TimeoutException) { throw CapabilityUnavailable("系统输入查询忙，稍后重试") }
        catch(e:ExecutionException) { throw unwrapDeviceFailure(e.cause ?: e) }
    }
    override fun close() {
        val ui:List<PreparedDeviceQuery<Long>>
        val raw:List<OwnedDeviceQuery<Long>>
        val workers:List<ThreadPoolExecutor>
        synchronized(lock) { closed=true;ui=pendingUi.toList();raw=pendingRaw.toList();workers=listOfNotNull(uiPreparation,rawWorker) }
        var failure:Throwable?=null
        fun attempt(block:()->Unit) { try { block() } catch(t:Throwable) { if(failure==null)failure=t else if(failure!==t)failure!!.addSuppressed(t) } }
        ui.forEach { query -> attempt { query.cancel { uiPreparation?.remove(it) } } }
        raw.forEach { query -> attempt { rawWorker?.remove(query);query.cancelQueued() } }
        workers.forEach { attempt { it.shutdown() } }
        val deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(2)
        workers.forEach { executor -> attempt {
            check(inWorker.get()!=true) { "触摸工作线程不能等待自身退出" }
            check(executor.awaitTermination((deadline-System.nanoTime()).coerceAtLeast(0),TimeUnit.NANOSECONDS)) { "系统输入工作线程仍在结束" }
        } }
        attempt { check(isIdle()) { "系统输入查询仍在结束" } }
        failure?.let { throw it }
    }
}
