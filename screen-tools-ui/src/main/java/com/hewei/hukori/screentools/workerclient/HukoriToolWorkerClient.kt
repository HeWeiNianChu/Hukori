package com.hewei.hukori.screentools.workerclient

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.ScreenToolWorkerProtocol
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** Host supplies a user-scoped binding and existing bounded I/O/UI dispatchers; no worker/native code. */
class HukoriToolWorkerClient(
    val sessionId: String,
    private val userId: Int,
    private val displayId: Int,
    private val expectedUid: Int,
    private val component: ComponentName,
    private val bind: (ServiceConnection) -> Boolean,
    private val unbind: (ServiceConnection) -> Unit,
    private val io: Executor,
    private val ui: Handler,
    private val changed: (String, Long) -> Unit,
    private val failed: (Throwable) -> Unit,
    private val retired: () -> Unit,
) {
    private val lock = Any()
    private val owner = Binder()
    private val requests = LinkedHashMap<String, Request>()
    private val launches = LinkedHashMap<String, Launch>()
    private val failedResults = LinkedHashSet<Reply>()
    private var started = false
    private var closing = false
    private var bindFinished = false
    private var bound = false
    private var unbinding = false
    private var cleanupFailure: Throwable? = null
    private var didRetire = false
    private var server: IHukoriScreenToolWorker? = null
    private var remote: IHukoriScreenToolWork? = null
    private var peer: IBinder? = null
    private var deathLinked = false
    private var openStarted = false
    private var openFinished = false
    private var remoteRetired = true
    private var closingRemote = false
    private var calls = 0
    private var uiCalls = 0
    private var ready: ((Result<HukoriToolWorkerClient>) -> Unit)? = null
    private var readySent = false
    private val lastRevision = HashMap<String, Long>()
    private val pendingChanges = LinkedHashMap<String, Long>()
    private var changePosted = false
    private val startupDeadline = Runnable { fail(CancellationException("连接屏幕工具工作服务超时")) }
    private val death = IBinder.DeathRecipient { peerDied() }
    val isRetired: Boolean get() = synchronized(lock) { didRetire }

    /** Caller retains the returned lease through its source window's real drag-end event. */
    suspend fun openDrag(): IHukoriScreenToolDrag = kotlin.coroutines.suspendCoroutine { continuation ->
        val id = UUID.randomUUID().toString()
        val resumed = java.util.concurrent.atomic.AtomicBoolean()
        fun complete(result: Result<IHukoriScreenToolDrag>) {
            if (resumed.compareAndSet(false, true)) continuation.resumeWith(result)
        }
        dispatch({
            val endpoint = synchronized(lock) { check(!closing && !remoteRetired); requireNotNull(remote) }
            val lease = endpoint.openDrag(id)
            complete(Result.success(lease))
        }, { error ->
            complete(Result.failure(error))
            fail(error)
        })
    }

    init {
        ScreenToolWorkerProtocol.validateId(sessionId)
        require(expectedUid >= 10000 && expectedUid / 100000 == userId && displayId >= 0)
    }
    private fun report(error: Throwable) { try { failed(error) } catch (_: Throwable) { /* Diagnostic sinks do not own lifecycle. */ } }
    private fun authenticated() { require(Binder.getCallingUid() == expectedUid) { "屏幕工具回调 UID 不匹配" } }
    private fun dispatch(work: () -> Unit, rejected: (Throwable) -> Unit = ::report) {
        synchronized(lock) { calls++ }
        try {
            io.execute {
                try { work() } catch (error: Throwable) { rejected(error) }
                finally { synchronized(lock) { calls-- }; advance() }
            }
        } catch (error: Throwable) { synchronized(lock) { calls-- }; rejected(error); advance() }
    }
    private fun post(work: () -> Unit) = post(work, {})
    private fun post(work: () -> Unit, rejected: () -> Unit) {
        synchronized(lock) { uiCalls++ }
        if (!ui.post {
            try { work() } catch (error: Throwable) { report(error) }
            finally { synchronized(lock) { uiCalls-- }; advance() }
        }) {
            synchronized(lock) { uiCalls-- }
            rejected()
            report(IllegalStateException("屏幕工具 UI 线程已停止"))
            // A dead UI handler is a real lifecycle error, never a successful owner handoff.
            close()
        }
    }
    private fun ready(value: Result<HukoriToolWorkerClient>) {
        val callback = synchronized(lock) {
            if (readySent) return
            readySent = true
            ready.also { ready = null }
        }
        ui.removeCallbacks(startupDeadline)
        if (callback != null) post {
            callback(if (value.isSuccess && synchronized(lock) { closing }) Result.failure(CancellationException("工具会话已结束")) else value)
        }
    }
    fun start(callback: (Result<HukoriToolWorkerClient>) -> Unit) {
        synchronized(lock) { check(!started && !closing); started = true; ready = callback }
        if (!ui.postDelayed(startupDeadline, 15_000)) {
            synchronized(lock) { bindFinished = true }
            fail(IllegalStateException("屏幕工具 UI 线程不可用"))
            return
        }
        dispatch({
            try {
                val shouldBind = synchronized(lock) { !closing }
                // Android's binding contract requires unbind even for a rejected/null binding.
                if (shouldBind) synchronized(lock) { bound = true }
                val accepted = shouldBind && bind(connection)
                synchronized(lock) { bindFinished = true }
                if (shouldBind && !accepted) fail(IllegalStateException("无法连接屏幕工具工作服务"))
            } catch (error: Throwable) {
                synchronized(lock) { bindFinished = true }
                fail(error)
            }
        }, { synchronized(lock) { bindFinished = true }; fail(it) })
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            if (name != component) { fail(SecurityException("屏幕工具服务组件不匹配")); return }
            val accepted = synchronized(lock) {
                if (closing || peer != null) false else { peer = service; true }
            }
            if (!accepted) return
            dispatch({
                var attempted = false
                try {
                    service.linkToDeath(death, 0)
                    synchronized(lock) { deathLinked = true }
                    val endpoint = IHukoriScreenToolWorker.Stub.asInterface(service)
                    require(endpoint.version == ScreenToolWorkerProtocol.VERSION) { "屏幕工具工作服务协议不匹配，请安装匹配版本" }
                    synchronized(lock) { server = endpoint }
                    val open = synchronized(lock) {
                        if (closing) false else { openStarted = true; remoteRetired = false; attempted = true; true }
                    }
                    if (open) {
                        val work = endpoint.open(sessionId, userId, displayId, owner, events)
                        synchronized(lock) { remote = work; openFinished = true }
                        if (synchronized(lock) { closing }) requestClose() else ready(Result.success(this@HukoriToolWorkerClient))
                    }
                } catch (error: Throwable) {
                    synchronized(lock) { if (attempted) openFinished = true }
                    fail(error)
                    // If open's reply was lost, cancel by the same ID/owner. Never open/replay again.
                    if (attempted) requestClose()
                }
            }, ::fail)
        }
        override fun onServiceDisconnected(name: ComponentName) {
            fail(IllegalStateException("屏幕工具工作服务连接已断开"))
            val binder = synchronized(lock) { peer }
            if (binder != null && !binder.isBinderAlive) peerDied()
        }
        override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        override fun onNullBinding(name: ComponentName) = fail(IllegalStateException("屏幕工具工作服务不可用"))
    }
    private val events = object : IHukoriScreenToolEvents.Stub() {
        override fun changed(id: String, revision: Long, category: String) {
            authenticated()
            require(id == sessionId && category in setOf("pins", "preferences") && revision >= 0)
            val notify = synchronized(lock) {
                if (closing || revision <= (lastRevision[category] ?: -1L)) false else {
                    lastRevision[category] = revision; pendingChanges[category] = revision
                    if (changePosted) false else { changePosted = true; true }
                }
            }
            if (notify) post {
                val changes = synchronized(lock) { changePosted = false; pendingChanges.toMap().also { pendingChanges.clear() } }
                if (!synchronized(lock) { closing }) changes.forEach { (kind, stamp) -> changed(kind, stamp) }
            }
        }
        override fun state(id: String, phase: String, message: String) {
            authenticated(); require(id == sessionId && message.length <= 4096)
            when (phase) {
                "RETIRED" -> sessionReleased()
                "RELEASE_FAILED" -> report(IllegalStateException(message))
                else -> report(IllegalStateException("未知工具会话阶段：${phase.take(80)}"))
            }
        }
    }
    class Reply internal constructor(val data: JSONObject, frame: HukoriScreenToolFrame?, buffer: HukoriScreenToolBuffer?) : AutoCloseable {
        private var image = frame
        private var bytes = buffer
        fun takeFrame(): HukoriScreenToolFrame? = synchronized(this) { image.also { image = null } }
        fun takeBuffer(): HukoriScreenToolBuffer? = synchronized(this) { bytes.also { bytes = null } }
        override fun close(): Unit = synchronized(this) {
            var failure: Throwable? = null
            try { image?.close(); image = null } catch (error: Throwable) { failure = error }
            try { bytes?.close(); bytes = null } catch (error: Throwable) { if (failure == null) failure = error else failure.addSuppressed(error) }
            failure?.let { throw it }
        }
    }
    private fun release(reply: Reply) {
        try { reply.close(); synchronized(lock) { failedResults.remove(reply) } }
        catch (error: Throwable) { synchronized(lock) { failedResults.add(reply) }; report(error) }
    }
    /** Transfers the two optional descriptor owners even on local admission failure. */
    fun execute(operation: String, payload: JSONObject = JSONObject(), frame: HukoriScreenToolFrame? = null,
                scene: HukoriScreenToolBuffer? = null, complete: (Result<Reply>) -> Unit): Request {
        val input = Reply(JSONObject(), frame, scene)
        try {
            require(operation in ScreenToolWorkerProtocol.operations)
            val wire = payload.toString().also(ScreenToolWorkerProtocol::validatePayload)
            val request = Request(UUID.randomUUID().toString(), operation, wire, input, frame, scene, complete)
            synchronized(lock) {
                check(!closing && remote != null && !remoteRetired && failedResults.isEmpty() && cleanupFailure == null)
                require(requests.size < ScreenToolWorkerProtocol.MAX_REQUESTS_PER_SESSION) { "屏幕工具请求队列已满" }
                requests[request.id] = request
            }
            dispatch(request::send, request::notSent)
            return request
        } catch (error: Throwable) { release(input); throw error }
    }
    inner class Request internal constructor(val id: String, private val operation: String, private val wire: String,
        private val input: Reply, private val frame: HukoriScreenToolFrame?, private val scene: HukoriScreenToolBuffer?,
        private val complete: (Result<Reply>) -> Unit) {
        private val terminal = AtomicBoolean()
        private var sent = false
        private var uncertainSubmission = false
        private var sending = false
        private var sendFinished = false
        private var cancelled = false
        private var remoteFinished = false
        private var delivering = 0
        private var releasedInput = false
        private var releasingInput = false
        private val callback = object : IHukoriScreenToolWorkResult.Stub() {
            override fun complete(requestId: String, payload: String, frame: HukoriScreenToolFrame?, buffer: HukoriScreenToolBuffer?) {
                val response = Reply(JSONObject(), frame, buffer)
                try {
                    authenticated(); require(requestId == id)
                    ScreenToolWorkerProtocol.validatePayload(payload)
                    require(buffer == null || operation == "allocateScene")
                    require(frame == null || !frame.memory.isMutable || operation == "allocateImage")
                    dispatch({
                        try {
                            val result = JSONObject(payload)
                            when (result.getString("status")) {
                                "OK" -> {
                                    val reply = Reply(result.getJSONObject("data"), response.takeFrame(), response.takeBuffer())
                                    emit(Result.success(reply))
                                }
                                "ERROR" -> emit(Result.failure(IllegalStateException(result.optString("message", "工具处理失败"))))
                                "CANCELLED" -> emit(Result.failure(CancellationException("工具处理取消：${result.optString("outcome")}")))
                                else -> error("未知工具处理结果")
                            }
                        } catch (error: Throwable) { emit(Result.failure(error)) }
                        finally { release(response) }
                    }, { release(response); emit(Result.failure(it)) })
                } catch (error: Throwable) { release(response); report(error); cancel() }
            }
            override fun retired(requestId: String) {
                authenticated(); require(requestId == id)
                synchronized(this@Request) { remoteFinished = true }
                settle()
            }
        }
        internal fun send() {
            val send = synchronized(this) {
                if (cancelled) false else { sending = true; sent = true; true }
            }
            try {
                if (send) requireNotNull(synchronized(lock) { remote }).execute(id, operation, wire, frame, scene, callback)
                else synchronized(this) { remoteFinished = true }
            } catch (error: Throwable) {
                synchronized(this) { uncertainSubmission = true }
                emit(Result.failure(error))
                if (synchronized(lock) { peer?.isBinderAlive == false }) peerDied()
                // Live peer + uncertain submission stays owned until close/death/retired.
                else requestClose()
            } finally {
                synchronized(this) { sending = false; sendFinished = true }
                releaseInput(); settle()
            }
            if (synchronized(this) { cancelled && sent }) sendCancel()
        }
        internal fun notSent(error: Throwable) {
            synchronized(this) { sendFinished = true; remoteFinished = true }
            emit(Result.failure(error)); releaseInput(); settle()
        }
        private fun emit(result: Result<Reply>) {
            if (!terminal.compareAndSet(false, true)) { result.getOrNull()?.let(::release); return }
            synchronized(this) { delivering++ }
            val finish = {
                result.getOrNull()?.let(::release)
                synchronized(this) { delivering-- }; settle()
            }
            post({
                try {
                    val cancelledNow = synchronized(this) { cancelled } || synchronized(lock) { closing }
                    complete(if (cancelledNow && result.isSuccess) Result.failure(CancellationException("工具结果到达时会话已结束")) else result)
                } finally { finish() }
            }, finish)
        }
        fun cancel() {
            val send = synchronized(this) { cancelled = true; sent && sendFinished }
            emit(Result.failure(CancellationException(if (synchronized(this) { sent }) "取消已请求，已提交操作的结果可能未知" else "工具请求在提交前取消")))
            if (send) sendCancel()
            releaseInput(); settle()
        }
        private fun sendCancel() = dispatch({ synchronized(lock) { remote }?.cancel(id) })
        private fun releaseInput() {
            synchronized(this) { if (!sendFinished || sending || releasedInput || releasingInput) return; releasingInput = true }
            try { input.close(); synchronized(this) { releasedInput = true } }
            catch (error: Throwable) { report(error) }
            finally { synchronized(this) { releasingInput = false } }
        }
        internal fun processDied() {
            synchronized(this) { remoteFinished = true }
            emit(Result.failure(IllegalStateException("工具进程已退出，已提交操作的结果未知")))
            releaseInput(); settle()
        }
        internal fun sessionReleased() {
            synchronized(this) { if (uncertainSubmission) remoteFinished = true }
            settle()
        }
        internal fun retryCleanup() { releaseInput(); settle() }
        private fun settle() {
            val finished = synchronized(this) { remoteFinished && sendFinished && releasedInput && delivering == 0 && terminal.get() }
            if (finished) synchronized(lock) { requests.remove(id, this) }
            advance()
        }
    }
    private fun fail(error: Throwable) {
        report(error); ready(Result.failure(error)); close()
    }
    private fun peerDied() {
        val owned = synchronized(lock) { remoteRetired = true; requests.values.toList() }
        owned.forEach { it.processDied() }
        synchronized(lock) { launches.values.toList() }.forEach { it.remoteExited() }
        fail(IllegalStateException("屏幕工具工作进程已退出"))
    }
    private fun sessionReleased() {
        val pending = synchronized(lock) { remoteRetired = true; requests.values.toList() }
        pending.forEach { it.sessionReleased() }
        synchronized(lock) { launches.values.toList() }.forEach { it.remoteExited() }
        advance()
    }
    fun close() {
        val owned = synchronized(lock) {
            closing = true; pendingChanges.clear()
            if (!started) bindFinished = true
            requests.values.toList()
        }
        ui.removeCallbacks(startupDeadline)
        ready(Result.failure(CancellationException("屏幕工具会话已关闭")))
        owned.forEach { it.cancel() }
        synchronized(lock) { launches.values.toList() }.forEach { it.close() }
        requestClose(); advance()
    }
    /** Explicit retry only; failed descriptor/remote cleanup never schedules itself periodically. */
    fun retryClose() {
        synchronized(lock) { cleanupFailure = null }
        synchronized(lock) { failedResults.toList() }.forEach(::release)
        synchronized(lock) { requests.values.toList() }.forEach { it.retryCleanup() }
        close()
    }
    private fun requestClose() {
        val endpoint = synchronized(lock) {
            if (!openStarted || !openFinished || remoteRetired || closingRemote) return
            closing = true; closingRemote = true
            server
        }
        if (endpoint == null) { synchronized(lock) { closingRemote = false }; return }
        dispatch({
            try {
                if (endpoint.closeSession(sessionId, owner)) sessionReleased()
            } finally { synchronized(lock) { closingRemote = false } }
        }, { synchronized(lock) { closingRemote = false }; report(it) })
    }
    private fun advance() {
        val release = synchronized(lock) {
            if (!closing || didRetire || unbinding || !bindFinished || calls != 0 || uiCalls != 0 ||
                !remoteRetired || requests.isNotEmpty() || launches.isNotEmpty() || failedResults.isNotEmpty() || cleanupFailure != null) false
            else { unbinding = true; true }
        }
        if (!release) return
        dispatch({
            try {
                val shouldUnbind = synchronized(lock) { bound }
                if (shouldUnbind) { unbind(connection); synchronized(lock) { bound = false } }
                val binder = synchronized(lock) { peer }
                if (binder != null && synchronized(lock) { deathLinked }) {
                    try { binder.unlinkToDeath(death, 0) } catch (_: NoSuchElementException) { /* The peer already died. */ }
                    synchronized(lock) { deathLinked = false }
                }
                synchronized(lock) { remote = null; server = null; peer = null; didRetire = true }
                post { retired() }
            } catch (error: Throwable) { synchronized(lock) { unbinding = false; cleanupFailure = error }; report(error) }
        }, { synchronized(lock) { unbinding = false; cleanupFailure = it }; report(it) })
    }

    /** The relay reports the actual app-UID startActivity return, separately from its destruction. */
    data class LaunchReply(val accepted: Boolean, val image: JSONObject? = null)
    fun launch(context: android.content.Context, payload: JSONObject, complete: (Result<LaunchReply>) -> Unit): AutoCloseable {
        val wire = payload.toString().also(ScreenToolWorkerProtocol::validatePayload)
        val entry = Launch(UUID.randomUUID().toString(),context,wire,complete)
        synchronized(lock) {
            check(!closing && remote != null && !remoteRetired)
            check(launches.size < 2) { "已有外部打开请求正在处理" }
            launches[entry.id] = entry
        }
        dispatch(entry::send, entry::notStarted)
        return entry
    }
    private inner class Launch(val id: String, private val context: android.content.Context,
                               private val payload: String, private val complete: (Result<LaunchReply>) -> Unit) : AutoCloseable {
        private var cancelled = false
        private var sent = false
        private var sendFinished = false
        private var remoteFinished = false
        private val resultSent = AtomicBoolean()
        private val deadline = Runnable { close() }
        private val callback = object : IHukoriScreenToolLaunchResult.Stub() {
            override fun complete(requestId: String, status: String, message: String) {
                authenticated(); require(requestId == id && message.length <= 2048)
                emit(when (status) {
                    "ACCEPTED" -> Result.success(LaunchReply(true))
                    "FAILED" -> Result.failure(IllegalStateException(message.ifBlank { "外部应用打开失败" }))
                    "CANCELLED" -> Result.failure(CancellationException(message))
                    else -> Result.failure(IllegalStateException("未知外部打开结果"))
                })
            }
            override fun selected(requestId: String, imageJson: String) {
                authenticated(); require(requestId == id)
                ScreenToolWorkerProtocol.validatePayload(imageJson)
                val image = JSONObject(imageJson)
                ScreenToolWorkerProtocol.validateId(image.getString("imageId"))
                emit(Result.success(LaunchReply(true, image)))
            }
            override fun retired(requestId: String) {
                authenticated(); require(requestId == id)
                synchronized(this@Launch) { remoteFinished = true }
                settle()
            }
        }
        fun send() {
            val endpoint = synchronized(lock) { remote }
            try {
                if (synchronized(this) { cancelled }) { synchronized(this) { remoteFinished = true }; return }
                val allowance = if (JSONObject(payload).optString("kind") == "pickImage") 300_000L else 30_000L
                check(ui.postDelayed(deadline, allowance)) { "外部打开截止通知不可用" }
                synchronized(this) { sent = true }
                val pending = requireNotNull(endpoint).prepareLaunch(id,payload,callback)
                require(pending.creatorUid == expectedUid && pending.creatorPackage == component.packageName && pending.isActivity) { "外部打开身份不匹配" }
                if (!synchronized(this) { cancelled } && !synchronized(lock) { closing }) {
                    val options = android.app.ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
                    if (android.os.Build.VERSION.SDK_INT >= 34)
                        options.setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                    pending.send(context,0,null,null,null,null,options.toBundle())
                } else endpoint.cancelLaunch(id)
            } catch (error: Throwable) {
                emit(Result.failure(error))
                // A lost prepare/send response is not evidence that no Activity was created.
                // Close the same remote session; its actual RETIRED/death resolves ownership.
                if (synchronized(this) { sent }) fail(error)
                else synchronized(this) { remoteFinished = true }
            } finally {
                synchronized(this) { sendFinished = true }
                if (synchronized(this) { cancelled && sent && !remoteFinished }) dispatch({ endpoint?.cancelLaunch(id) })
                settle()
            }
        }
        fun notStarted(error: Throwable) {
            synchronized(this) { sendFinished = true; remoteFinished = true }
            emit(Result.failure(error)); settle()
        }
        private fun emit(value: Result<LaunchReply>) {
            if (!resultSent.compareAndSet(false,true)) return
            ui.removeCallbacks(deadline)
            post {
                complete(if (synchronized(this) { cancelled } || synchronized(lock) { closing })
                    Result.failure(CancellationException("外部打开请求已结束；已提交效果可能已经发生")) else value)
            }
        }
        override fun close() {
            val send = synchronized(this) { cancelled = true; sent && sendFinished && !remoteFinished }
            emit(Result.failure(CancellationException("外部打开已取消")))
            if (send) dispatch({ synchronized(lock) { remote }?.cancelLaunch(id) })
            settle()
        }
        fun remoteExited() {
            synchronized(this) { remoteFinished = true }
            emit(Result.failure(CancellationException("工作会话已退出，外部打开结果未知")))
            settle()
        }
        private fun settle() {
            if (synchronized(this) { sendFinished && remoteFinished }) {
                ui.removeCallbacks(deadline)
                synchronized(lock) { launches.remove(id,this) }
            }
            advance()
        }
    }
}
