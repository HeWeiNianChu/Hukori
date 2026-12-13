package com.hewei.hukori.screentools.worker

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.ScreenToolImageLimits
import com.hewei.hukori.model.ScreenToolWorkerProtocol
import com.hewei.hukori.screentools.lifecycle.HukoriResourceBudget
import org.json.JSONObject
import java.util.concurrent.CancellationException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong

/** App-UID-only computational service. This class is never instantiated by the system window host. */
class HukoriScreenToolWorkerService : Service() {
    private val lock = Any()
    private val sessions = LinkedHashMap<String, Session>()
    private val wireBudget = HukoriResourceBudget(128L * 1024 * 1024)
    private val revision = AtomicLong()
    private lateinit var diagnostics: HukoriWorkerDiagnostics
    private lateinit var pool: HukoriToolWorkPool
    private lateinit var processor: HukoriToolProcessor
    @Volatile private var closing = false
    private var poolClosing = false

    override fun onCreate() {
        super.onCreate()
        diagnostics = HukoriWorkerDiagnostics(applicationContext)
        try {
            check(Process.myUid() == applicationInfo.uid && Process.myUid() % 100000 >= 10000) { "屏幕工具工作服务必须运行于应弦应用 UID" }
            pool = HukoriToolWorkPool(diagnostics::record)
            processor = HukoriToolProcessor(applicationContext, diagnostics::record, ::changed)
            // A new bind is an explicit recovery occasion, never a periodic teardown retry.
            retained.toList().forEach { it.closeOwned() }
        } catch (error: Throwable) { closing = true; diagnostics.record(error) }
    }
    private fun allowedCaller(): Int = Binder.getCallingUid().also {
        if (it != Process.SYSTEM_UID && it != Process.myUid()) throw SecurityException("屏幕工具工作服务调用方不匹配")
    }
    private val binder = object : IHukoriScreenToolWorker.Stub() {
        override fun getVersion(): Int { allowedCaller(); return ScreenToolWorkerProtocol.VERSION }
        override fun closeSession(id: String, owner: IBinder): Boolean {
            val uid = allowedCaller()
            ScreenToolWorkerProtocol.validateId(id)
            val selected = synchronized(lock) { sessions[id] } ?: return true
            require(selected.uid == uid && selected.owner == owner) { "工具会话清理 owner 不匹配" }
            selected.stop()
            return false // RETIRED is a separate event, not the acceptance of this close request.
        }
        override fun open(id: String, userId: Int, displayId: Int, owner: IBinder, events: IHukoriScreenToolEvents): IHukoriScreenToolWork {
            val uid = allowedCaller()
            ScreenToolWorkerProtocol.validateId(id)
            require(userId == Process.myUid() / 100000 && displayId >= 0) { "屏幕工具用户或显示屏不匹配" }
            check(retained.isEmpty()) { "上一个工具工作服务尚未实际退出，请检查本地诊断后重试" }
            val session = Session(id, uid, displayId, owner, events)
            var linked = false
            try {
                owner.linkToDeath(session.death, 0); linked = true
                synchronized(lock) {
                    check(!closing && !session.stopped) { "屏幕工具服务或所属会话已关闭" }
                    require(!sessions.containsKey(id) && sessions.size < ScreenToolWorkerProtocol.MAX_SESSIONS) { "工具会话标识重复或会话数量超过预算" }
                    session.linked = true; sessions[id] = session
                }
                return session
            } catch (error: Throwable) {
                if (linked) try { owner.unlinkToDeath(session.death, 0) } catch (cleanup: Throwable) { diagnostics.record(cleanup) }
                throw error
            }
        }
    }
    override fun onBind(intent: Intent): IBinder = binder
    override fun onUnbind(intent: Intent): Boolean { closeOwned(); return false }
    override fun onDestroy() { closeOwned(); super.onDestroy() }

    private inner class Session(
        val id: String, val uid: Int, val displayId: Int, val owner: IBinder, val events: IHukoriScreenToolEvents,
    ) : IHukoriScreenToolWork.Stub() {
        private val requests = LinkedHashMap<String, Request>()
        @Volatile var stopped = false
        var linked = false
        private var cleaning = false
        private var preparingLaunches = 0
        private val drags = LinkedHashMap<String, HukoriToolDragLease>()
        private val launches = HukoriToolLaunches(applicationContext, id, displayId, pool,
            { uri, control -> processor.pickImage(id, uri, control) }, diagnostics::record, ::finishIfEmpty)
        val death = IBinder.DeathRecipient { stop(true) }
        private inner class Request(val job: HukoriToolJob<HukoriToolReply>) { @Volatile var ticket: HukoriToolWorkPool.Ticket? = null }
        private fun caller() = DialogCaller.enforceUid(uid)
        override fun openDrag(requestId: String): IHukoriScreenToolDrag {
            caller(); ScreenToolWorkerProtocol.validateId(requestId)
            require(uid == Process.SYSTEM_UID) { "仅系统窗口需要应用 UID 拖放代理" }
            val drag = HukoriToolDragLease(uid, "$packageName.screen-tools-images", diagnostics::record) {
                synchronized(lock) { drags.remove(requestId) }
                finishIfEmpty()
            }
            synchronized(lock) {
                check(!closing && !stopped && sessions[id] === this && drags.isEmpty())
                drags[requestId] = drag
            }
            return drag
        }
        override fun prepareLaunch(requestId: String, payload: String, callback: IHukoriScreenToolLaunchResult): android.app.PendingIntent {
            caller()
            ScreenToolWorkerProtocol.validateId(requestId)
            ScreenToolWorkerProtocol.validatePayload(payload)
            synchronized(lock) {
                check(!closing && !stopped && sessions[id] === this)
                check(preparingLaunches < 2) { "打开请求准备队列已满" }
                preparingLaunches++
            }
            try { return launches.prepare(requestId, processor.launchIntent(id,payload), callback) }
            finally { synchronized(lock) { preparingLaunches-- }; finishIfEmpty() }
        }
        override fun cancelLaunch(requestId: String) { caller(); launches.cancel(requestId) }
        override fun execute(requestId: String, operation: String, payload: String, frame: HukoriScreenToolFrame?, scene: HukoriScreenToolBuffer?, callback: IHukoriScreenToolWorkResult) {
            val resources = HukoriToolResources()
            // Once the parcel arrives this endpoint owns its descriptor, even on validation failure.
            var frameCharge: AutoCloseable? = null
            if (frame != null) resources.own(AutoCloseable { frame.close(); frameCharge?.close() })
            var sceneCharge: AutoCloseable? = null
            if (scene != null) resources.own(AutoCloseable { scene.close(); sceneCharge?.close() })
            var registered: Request? = null
            try {
                caller()
                ScreenToolWorkerProtocol.validateId(requestId)
                require(operation in ScreenToolWorkerProtocol.operations) { "未知屏幕工具操作" }
                ScreenToolWorkerProtocol.validatePayload(payload)
                if (scene != null) {
                    require(operation in setOf("exportImage", "saveImage", "copyImage") && !scene.isMutable && scene.size <= ScreenToolWorkerProtocol.MAX_SCENE_BYTES)
                    sceneCharge = wireBudget.reserve(scene.size.toLong())
                }
                if (frame != null) {
                    require(!frame.memory.isMutable) { "图像数据尚未封存" }
                    frameCharge = wireBudget.reserve(ScreenToolImageLimits.bytes(frame.width, frame.height).toLong())
                }
                val job = HukoriToolJob<HukoriToolReply>(
                    { control, owned -> processor.execute(id, displayId, operation, payload, frame, scene, control, owned) }, resources,
                    { outcome -> reply(requestId, callback, outcome) },
                    {
                        try { callback.retired(requestId) } catch (error: Throwable) { diagnostics.record(error) }
                        synchronized(lock) { requests.remove(requestId, registered) }
                        finishIfEmpty()
                    }, diagnostics::record,
                )
                val request = Request(job)
                synchronized(lock) {
                    check(!closing && !stopped && sessions[id] === this) { "屏幕工具会话已关闭" }
                    require(requests.size < ScreenToolWorkerProtocol.MAX_REQUESTS_PER_SESSION && !requests.containsKey(requestId)) { "工具请求数量超限或标识重复" }
                    requests[requestId] = request; registered = request
                }
                val callbackDeath = IBinder.DeathRecipient { cancelOwned(requestId) }
                callback.asBinder().linkToDeath(callbackDeath, 0)
                resources.own(AutoCloseable {
                    try { callback.asBinder().unlinkToDeath(callbackDeath, 0) } catch (_: NoSuchElementException) { /* Already dead/unlinked. */ }
                })
                if (stopped || job.cancellation.isCancelled) {
                    job.cancel(); job.notStarted(CancellationException("会话已关闭")); return
                }
                request.ticket = pool.submit(operation in ScreenToolWorkerProtocol.modelOperations, job::run,
                    { job.notStarted(RejectedExecutionException("工具工作被移出队列或队列已满")) })
                if (job.cancellation.isCancelled) request.ticket?.removeQueued()
            } catch (error: Throwable) {
                diagnostics.record(error)
                if (registered != null) registered?.job?.notStarted(error)
                else {
                    var released = false
                    try { resources.close(); released = true } catch (cleanup: Throwable) { diagnostics.record(cleanup); failedParcels.add(resources) }
                    try {
                        callback.complete(requestId.take(128), errorWire(error), null, null)
                        if (released) callback.retired(requestId.take(128))
                    } catch (callbackError: Throwable) { diagnostics.record(callbackError) }
                }
            }
        }
        private fun reply(id: String, callback: IHukoriScreenToolWorkResult, outcome: HukoriToolOutcome<HukoriToolReply>) {
            var frame: HukoriScreenToolFrame? = null
            var buffer: HukoriScreenToolBuffer? = null
            val payload = try {
                val wire = JSONObject().put("status", outcome.state.name)
                when (outcome.state) {
                    HukoriToolOutcome.State.OK -> { wire.put("data", requireNotNull(outcome.value).data); frame = outcome.value.frame; buffer = outcome.value.buffer }
                    HukoriToolOutcome.State.ERROR -> wire.put("message", outcome.error?.message?.take(2048) ?: "工具处理失败")
                    HukoriToolOutcome.State.CANCELLED -> wire.put("outcome", if (outcome.started) "UNKNOWN_IF_IN_FLIGHT" else "NOT_STARTED")
                }
                wire.toString().also(ScreenToolWorkerProtocol::validatePayload)
            } catch (error: Throwable) { frame = null; buffer = null; diagnostics.record(error); errorWire(error) }
            callback.complete(id, payload, frame, buffer)
        }
        override fun cancel(requestId: String) { caller(); cancelOwned(requestId) }
        private fun cancelOwned(requestId: String) {
            val request = synchronized(lock) { requests[requestId] } ?: return
            request.job.cancel(); request.ticket?.removeQueued()
        }
        override fun close() { caller(); stop() }
        fun stop(sourceDied: Boolean = false) {
            val pending = synchronized(lock) { stopped = true; requests.keys.toList() }
            pending.forEach(::cancelOwned)
            synchronized(lock) { drags.values.toList() }.forEach { it.stop(sourceDied) }
            launches.close()
            finishIfEmpty()
        }
        private fun finishIfEmpty() {
            synchronized(lock) {
                if (!stopped || requests.isNotEmpty() || drags.isNotEmpty() || preparingLaunches != 0 || !launches.isRetired || cleaning || sessions[id] !== this) return
                cleaning = true
            }
            try {
                pool.submitCleanup(false, {
                    try {
                        processor.closeSession(id)
                        if (linked) {
                            try { owner.unlinkToDeath(death, 0) } catch (_: NoSuchElementException) { }
                            linked = false
                        }
                        synchronized(lock) { sessions.remove(id, this) }
                        try { events.state(id, "RETIRED", "") } catch (error: Throwable) { diagnostics.record(error) }
                        idleOrClose()
                    } catch (error: Throwable) { cleanupFailed(error) }
                }, { cleanupFailed(RejectedExecutionException("会话清理尚未入队")) })
            } catch (_: RejectedExecutionException) { /* Callback retains this session and reports the exact phase. */ }
        }
        private fun cleanupFailed(error: Throwable) {
            synchronized(lock) { cleaning = false }
            diagnostics.record(error)
            try { events.state(id, "RELEASE_FAILED", error.message.orEmpty().take(2048)) } catch (failure: Throwable) { diagnostics.record(failure) }
        }
    }
    private fun changed(category: String) {
        val version = revision.incrementAndGet()
        val current = synchronized(lock) { sessions.values.filterNot { it.stopped } }
        current.forEach { session ->
            try { session.events.changed(session.id, version, category) } catch (error: Throwable) { diagnostics.record(error) }
        }
    }
    private fun idleOrClose() {
        val teardown = synchronized(lock) {
            if (sessions.isNotEmpty()) return
            if (closing) {
                if (poolClosing) return
                poolClosing = true; true
            } else false
        }
        if (teardown) pool.shutdown {
            processor.close()
            synchronized(failedParcels) {
                val copy = failedParcels.toList()
                copy.forEach { it.close(); failedParcels.remove(it) }
            }
            retained.remove(this)
        } else try {
            pool.submitCleanup(true, {
                if (synchronized(lock) { sessions.isEmpty() }) processor.closeModels()
            }, {})
        } catch (_: RejectedExecutionException) { /* Another idle cleanup already owns the reserved slot. */ }
    }
    private fun closeOwned() {
        if (!::pool.isInitialized || !::processor.isInitialized) return
        val current = synchronized(lock) { closing = true; retained.add(this); sessions.values.toList() }
        current.forEach { it.stop() }
        if (poolClosing) { if (pool.awaitClosed(0)) retained.remove(this) else pool.retryCleanup() }
        else idleOrClose()
    }
    private fun errorWire(error: Throwable) = JSONObject().put("status", "ERROR").put("message", error.message.orEmpty().take(2048)).toString()
    private val failedParcels = java.util.Collections.synchronizedList(ArrayList<HukoriToolResources>())
    private companion object {
        val retained = java.util.concurrent.ConcurrentHashMap.newKeySet<HukoriScreenToolWorkerService>()
    }
}
