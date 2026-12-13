package com.hewei.hukori.screentools

import android.content.ComponentName
import android.content.ServiceConnection
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** Binding is prepared off the window thread; the actual ServiceConnection has one owner. */
data class HukoriToolWorkerBinding(
    val uid: Int,
    val component: ComponentName,
    val bind: (ServiceConnection) -> Boolean,
    val unbind: (ServiceConnection) -> Unit,
)

/** Shared renderer host. It never contains the app worker's native algorithms or storage. */
class HukoriScreenToolHost(
    private val ui: Handler,
    private val io: Executor,
    private val windows: HukoriWindowFactory,
    private val currentUser: () -> Int,
    private val prepareWorker: (ScreenToolRequest) -> HukoriToolWorkerBinding,
    private val authenticate: () -> Unit,
    private val report: (Throwable) -> Unit,
    private val changed: () -> Unit = {},
    private val appearanceProvider: () -> AppearancePreferences = { AppearancePreferences() },
) : IHukoriScreenToolHost.Stub(), AutoCloseable {
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val job = SupervisorJob()
    private val scope = CoroutineScope(job + ui.asCoroutineDispatcher("Hukori tool host") +
        CoroutineExceptionHandler { _, error -> report(error) })
    private val dispatcher = io.asCoroutineDispatcher()
    @Volatile private var closing = false
    val isIdle: Boolean get() = synchronized(lock) { entries.isEmpty() }
    val isRetired: Boolean get() = closing && isIdle && job.isCompleted

    private fun notifyChanged() {
        if (closing && isIdle) job.complete()
        changed()
    }

    override fun getVersion(): Int { authenticate(); return ScreenToolWorkerProtocol.VERSION }
    override fun start(payload: String, platform: IHukoriScreenToolPlatform, callback: IHukoriScreenToolSessionResult) {
        authenticate()
        var id = ""
        try {
            require(payload.toByteArray(Charsets.UTF_8).size <= ScreenToolActions.MAX_PAYLOAD_BYTES)
            DictionaryValues.checkJsonDepth(payload, 8)
            val request = Wire.json.decodeFromString<ScreenToolRequest>(payload)
            id = request.id
            ScreenToolWorkerProtocol.validateId(id)
            ScreenToolActions.validate(request.spec)
            require(request.userId == currentUser()) { "屏幕工具所属用户已变化" }
            val entry = Entry(request, platform, callback)
            synchronized(lock) {
                check(!closing && id !in entries && entries.size < ScreenToolWorkerProtocol.MAX_SESSIONS) { "屏幕工具宿主忙或会话已存在" }
                entries[id] = entry
            }
            entry.begin()
        } catch (error: Throwable) {
            report(error)
            // A duplicate start from the same owner cannot retire the original request.
            if (synchronized(lock) { entries[id]?.callback?.asBinder() == callback.asBinder() }) return
            // Rejected before ownership: both events are ordered on this oneway endpoint.
            reply(callback, id, "FAILED", JSONObject().put("status", "failed").put("message", error.message.orEmpty().take(2048)))
            reply(callback, id, "RETIRED", JSONObject().put("status", "retired"))
        }
    }
    override fun cancel(sessionId: String, owner: IHukoriScreenToolSessionResult) {
        authenticate(); ScreenToolWorkerProtocol.validateId(sessionId)
        val entry = synchronized(lock) { entries[sessionId] }
        if (entry == null) {
            // start/cancel are oneway calls on the same Binder, sent in that order.
            // This also settles a rejected/lost start without replaying the request.
            reply(owner, sessionId, "RETIRED", JSONObject().put("status", "retired"))
        } else {
            require(entry.callback.asBinder() == owner.asBinder()) { "屏幕工具 owner 不匹配" }
            entry.cancel()
        }
    }
    private fun reply(callback: IHukoriScreenToolSessionResult, id: String, phase: String, value: JSONObject) {
        val identity = Binder.clearCallingIdentity()
        try { callback.event(id, phase, value.put("sessionId", id).toString()) }
        catch (error: Throwable) { report(error) }
        finally { Binder.restoreCallingIdentity(identity) }
    }
    private fun post(block: () -> Unit) {
        if (!ui.post { try { block() } catch (error: Throwable) { report(error) } })
            report(IllegalStateException("屏幕工具窗口线程已停止；宿主保留未退出 owner"))
    }
    private inner class Entry(
        val request: ScreenToolRequest,
        val platform: IHukoriScreenToolPlatform,
        val callback: IHukoriScreenToolSessionResult,
    ) {
        private val cancelled = AtomicBoolean()
        private val platformDead = AtomicBoolean()
        private val callbackDead = AtomicBoolean()
        private val messages = Channel<Pair<String, String>>(8)
        @Volatile private var unsent: Pair<String, String>? = null
        private var starting: Job? = null
        private var sending: Job? = null
        private var cleanup: Job? = null
        private var cleanupAttempted = false
        private var cleanupDone = false
        private var failed = false
        private var platformLinked = false
        private var callbackLinked = false
        private var lease: HukoriWindowLease? = null
        private var session: HukoriScreenToolSession? = null
        private var sessionRetired = false
        private var removed = false
        private val platformDeath = IBinder.DeathRecipient { platformDead.set(true); cancel() }
        private val callbackDeath = IBinder.DeathRecipient { callbackDead.set(true); cancel() }

        private fun startSending() {
            if (sending?.isCompleted == false) return
            sending = scope.launch(dispatcher, start = CoroutineStart.LAZY) {
                while (true) {
                    val message = unsent ?: messages.receiveCatching().getOrNull() ?: break
                    unsent = message
                    val identity = Binder.clearCallingIdentity()
                    try {
                        if (!callbackDead.get()) callback.event(request.id, message.first, message.second)
                        unsent = null
                    } catch (error: Throwable) {
                        callbackDead.set(!callback.asBinder().isBinderAlive)
                        if (callbackDead.get()) unsent = null else throw error
                    }
                    finally { Binder.restoreCallingIdentity(identity) }
                }
            }.also { value ->
                value.invokeOnCompletion { error -> post {
                    if (error != null) {
                        report(error)
                        cancelled.set(true)
                        try { session?.close() } catch (release: Throwable) { report(release) }
                    }
                    advance()
                } }
                value.start()
            }
        }
        fun begin() = post {
            startSending()
            starting = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val binding = withContext(dispatcher) {
                        val identity = Binder.clearCallingIdentity()
                        try {
                            platform.asBinder().linkToDeath(platformDeath, 0); platformLinked = true
                            callback.asBinder().linkToDeath(callbackDeath, 0); callbackLinked = true
                            check(!cancelled.get() && !closing)
                            prepareWorker(request)
                        } finally { Binder.restoreCallingIdentity(identity) }
                    }
                    check(!cancelled.get() && !closing && request.userId == currentUser()) { "屏幕工具会话已结束或用户已切换" }
                    windows.requireType(request.spec.windowType, request.spec.windowQuery(request.kind))
                    val owned = windows.acquire(request.userId, request.spec.displayId.toInt(), request.spec.windowType).also { lease = it }
                    val value = HukoriScreenToolSession(request, owned, ui, io, platform, binding.uid, binding.component,
                        binding.bind, binding.unbind, { phase, result -> if (phase != "RETIRED") emit(phase, result) }, {
                            sessionRetired = true; advance()
                        }, appearance = appearanceProvider())
                    session = value; lease = null
                    value.start()
                } catch (error: Throwable) { fail(error) }
            }.also { it.invokeOnCompletion { post(::advance) }; it.start() }
        }
        private fun emit(phase: String, result: JSONObject) {
            val payload = result.put("sessionId", request.id).put("displayId", request.spec.displayId.toInt()).toString()
            ScreenToolWorkerProtocol.validatePayload(payload)
            check(messages.trySend(phase to payload).isSuccess) { "屏幕工具结果队列不可用" }
        }
        private fun fail(error: Throwable) {
            report(error)
            if (!failed) {
                failed = true
                try { emit("FAILED", JSONObject().put("status", "failed").put("message", error.message.orEmpty().take(2048))) }
                catch (transport: Throwable) { report(transport) }
            }
            cancelled.set(true)
            try { session?.close() } catch (release: Throwable) { report(release) }
            advance()
        }
        fun cancel() {
            cancelled.set(true)
            post {
                if (removed) return@post
                // Only an explicit cancellation or a real Binder death retries transport.
                // Rejection/completion itself never starts an automatic retry loop.
                if (sending?.isCompleted == true && (unsent != null || sending?.isCancelled == true)) startSending()
                if (cleanup?.isCompleted == true && !cleanupDone) cleanupAttempted = false
                try {
                    if (platformDead.get()) session?.peerDied() else session?.close()
                } catch (error: Throwable) { report(error) }
                advance()
            }
        }
        private fun advance() {
            check(Looper.myLooper() === ui.looper)
            if (removed) return
            if (starting?.isCompleted != true || session != null && !sessionRetired) return
            if (!cleanupAttempted) {
                cleanupAttempted = true
                cleanup = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val releases = com.hewei.hukori.screentools.lifecycle.HukoriCleanup()
                        releases.attempt { lease?.close(); lease = null }
                        withContext(dispatcher) {
                            releases.attempt {
                                if (platformLinked) {
                                    try { platform.asBinder().unlinkToDeath(platformDeath, 0) } catch (_: NoSuchElementException) { }
                                    platformLinked = false
                                }
                            }
                            releases.attempt {
                                if (callbackLinked) {
                                    try { callback.asBinder().unlinkToDeath(callbackDeath, 0) } catch (_: NoSuchElementException) { }
                                    callbackLinked = false
                                }
                            }
                        }
                        releases.finish()
                        session = null
                        emit("RETIRED", JSONObject().put("status", "retired"))
                        cleanupDone = true
                        messages.close()
                    } catch (error: Throwable) { report(error) }
                }.also { it.invokeOnCompletion { post(::advance) }; it.start() }
            }
            if (cleanupDone && cleanup?.isCompleted == true && sending?.isCompleted == true && sending?.isCancelled == false && unsent == null) {
                removed = true
                synchronized(lock) { entries.remove(request.id, this) }
                notifyChanged()
            }
        }
    }
    override fun close() {
        closing = true
        synchronized(lock) { entries.values.toList() }.forEach { it.cancel() }
        notifyChanged()
    }
}
