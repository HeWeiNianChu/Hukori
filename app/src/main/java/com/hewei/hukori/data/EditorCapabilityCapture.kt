package com.hewei.hukori.data

import com.hewei.hukori.ipc.IHukoriPickResult
import com.hewei.hukori.ipc.IHukoriRuntime
import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** One draft owns one request. Activity stop/rotation is deliberately not a cancellation boundary. */
class EditorCapabilityCapture(
    private val transport: () -> Transport,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val runtimeEvents: StateFlow<*>? = null,
) : AutoCloseable {
    interface Transport {
        fun start(request: CapabilityCaptureRequest, complete: (String, CapabilityCaptureResult) -> Unit): String
        fun cancel(id: String)
    }
    data class State(val running: Boolean = false, val error: String = "")
    private class Request(val generation: Any?, val receive: (CapabilityCaptureResult) -> Unit) {
        var port: Transport? = null
        var id: String? = null
        var early: Pair<String, CapabilityCaptureResult>? = null
    }
    val state = MutableStateFlow(State())
    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + dispatcher)
    private val lock = Any()
    private var closed = false
    private var current: Request? = null
    private var ioCalls = 0
    private val connection = runtimeEvents?.let { events -> scope.launch(start = CoroutineStart.UNDISPATCHED) {
        events.collect { generation ->
            val lost = synchronized(lock) { current?.let { it.generation !== generation } == true }
            if (lost) this@EditorCapabilityCapture.cancel("系统运行时已断开或切换，请重新开始采集")
        }
    } }

    fun start(request: CapabilityCaptureRequest, receive: (CapabilityCaptureResult) -> Unit) {
        cancel()
        val pending = Request(runtimeEvents?.value, receive)
        synchronized(lock) {
            check(!closed) { "采集草稿已结束" }
            if (ioCalls != 0) {
                state.value = State(error = "上一次采集请求尚未退出，请稍后重新开始")
                return
            }
            ioCalls++
            current = pending
            state.value = State(running = true)
        }
        // A blocking Binder request is retained until it returns. Cancellation must still cancel
        // its late receipt, rather than losing that ID at a cancellable withContext boundary.
        scope.launch(Dispatchers.IO) {
            try {
                val port = transport()
                synchronized(lock) {
                    if (closed || current !== pending) return@launch
                    check(runtimeEvents == null || pending.generation === runtimeEvents.value) { "系统运行时已切换" }
                    pending.port = port
                }
                val id = port.start(request) { deliveredId, result ->
                    val readyToDeliver = synchronized(lock) {
                        if (closed || current !== pending) false
                        else if (pending.id == null) { pending.early = deliveredId to result; false }
                        else true
                    }
                    if (readyToDeliver) deliver(pending, deliveredId, result)
                }
                val early: Pair<String, CapabilityCaptureResult>?
                val stale: Boolean
                synchronized(lock) {
                    pending.id = id
                    stale = closed || current !== pending || (runtimeEvents != null && pending.generation !== runtimeEvents.value)
                    early = pending.early
                    pending.early = null
                }
                if (stale) {
                    port.cancel(id)
                    synchronized(lock) { if (current === pending) { current = null; state.value = State(error = "系统运行时已切换，请重新开始采集") } }
                }
                else early?.let { deliver(pending, it.first, it.second) }
            } catch (error: Exception) {
                synchronized(lock) {
                    if (current === pending) {
                        current = null
                        state.value = State(error = (error.message ?: "临时采集不可用").take(512))
                    }
                }
            } finally { synchronized(lock) { ioCalls-- } }
        }
    }
    private fun deliver(request: Request, id: String, result: CapabilityCaptureResult) {
        scope.launch {
            val accepted = synchronized(lock) {
                if (closed || current !== request || (runtimeEvents != null && request.generation !== runtimeEvents.value)) false
                else { current = null; true }
            }
            if (!accepted) return@launch
            try {
                check(id == request.id) { "采集回执身份不匹配" }
                check(result.status == "CAPTURED") { result.error.ifBlank { "本次采集未完成" } }
                request.receive(result)
                synchronized(lock) { if (!closed && current == null) state.value = State() }
            } catch (error: Exception) {
                synchronized(lock) { if (!closed && current == null) state.value = State(error = (error.message ?: "无法应用采集结果").take(512)) }
            }
        }
    }
    fun cancel() = cancel("")
    private fun cancel(reason: String) {
        val request = synchronized(lock) {
            val previous = current
            current = null
            state.value = State(error = reason)
            previous
        } ?: return
        val id = synchronized(lock) { request.early = null; request.id?.also { ioCalls++ } } ?: return
        scope.launch(Dispatchers.IO) {
            try { request.port?.cancel(id) }
            catch (error: Exception) {
                synchronized(lock) {
                    if (!closed && current == null) state.value = State(error = "取消采集未获确认；后端将在本次超时后释放：${error.message.orEmpty().take(256)}")
                }
            } finally { synchronized(lock) { ioCalls-- } }
        }
    }
    override fun close() {
        synchronized(lock) { if (closed) return; closed = true }
        cancel()
        connection?.cancel()
        // Completes only after in-flight start/cancel calls return; no thread or periodic retry.
        owner.complete()
    }
    suspend fun awaitClosed() { owner.join() }
    companion object {
        fun binder(runtime: IHukoriRuntime): Transport {
            check(runtime.protocolVersion >= ShortcutCapabilities.MIN_RUNTIME_VERSION) { "临时采集需要加载新版系统模块" }
            return object : Transport {
                override fun start(request: CapabilityCaptureRequest, complete: (String, CapabilityCaptureResult) -> Unit): String {
                    val receive=complete
                    return runtime.startCapabilityCapture(Wire.json.encodeToString(request), object : IHukoriPickResult.Stub() {
                        override fun complete(id: String, result: String) {
                            val decoded = try {
                                require(result.length <= ShortcutCapabilities.MAX_BYTES * 2 + 2048)
                                DictionaryValues.checkJsonDepth(result, 64)
                                Wire.json.decodeFromString<CapabilityCaptureResult>(result)
                            } catch (_: Exception) { CapabilityCaptureResult("FAILED", error = "采集结果无效或超过预算") }
                            receive(id, decoded)
                        }
                    })
                }
                override fun cancel(id: String) = runtime.cancelCapabilityCapture(id)
            }
        }
    }
}
