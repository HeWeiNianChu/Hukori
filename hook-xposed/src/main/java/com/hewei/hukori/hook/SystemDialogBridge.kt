package com.hewei.hukori.hook

import android.os.SystemClock
import com.hewei.hukori.dialog.SystemDialogHost
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Local presentation, with bounded preparation/reply work off both UI Loopers. */
internal class SystemDialogBridge(private val user: () -> Int, private val appearance: () -> AppearancePreferences,
    private val host: SystemDialogHost, private val windows: com.hewei.hukori.ipc.HukoriWindowFactory,
    private val ui: HukoriRuntimeUi) : DialogPort, AutoCloseable {
    private val io = ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, ArrayBlockingQueue(64),
        { r -> ui.worker("hukori-dialog-prepare", r) }).apply { allowCoreThreadTimeOut(true) }
    private val closed = AtomicBoolean()
    private val generation = SystemClock.elapsedRealtimeNanos()
    private val queue = DialogQueue(::present)
    fun state(): DialogHostState {
        val state = windows.state(RuntimeWindowQuery())
        val error = state.error.ifEmpty { ui.failure?.message.orEmpty() }
        return DialogHostState(connected = !closed.get() && error.isEmpty(), levels = state.levels,
            captureAvailable = state.surfaceCaptureAvailable, error = error, inputPickerVersion = 2)
    }
    fun reset() = queue.failAll(CapabilityUnavailable("用户已切换"))
    fun isIdle() = queue.size() == 0 && host.isIdle() && io.activeCount == 0 && io.queue.isEmpty()
    override fun show(spec: DialogSpec, token: RunToken, complete: (Result<DialogReply>) -> Unit): AutoCloseable {
        token.check(); check(token.executionScope == user().toLong()); ui.checkReady(); check(!closed.get())
        windows.requireType(spec.style.windowType, RuntimeWindowQuery(capture = spec.style.capture))
        return queue.submit(spec, complete)
    }
    private fun present(id: String, spec: DialogSpec, complete: (Result<DialogReply>) -> Unit): AutoCloseable {
        val selected = user()
        val cancelled = AtomicBoolean()
        val local = AtomicReference<AutoCloseable?>()
        fun cleanupFailed(error: Throwable) {
            try { io.execute { queue.presentationFailed(id, error) } }
            catch (_: RejectedExecutionException) { queue.presentationFailed(id, error) }
        }
        io.execute {
            try {
                if (cancelled.get()) { complete(Result.failure(CancellationException())); return@execute }
                check(selected == user()) { "用户已切换" }
                val request = DialogRequest(id, selected, generation, DialogCapabilities.presentation(spec), appearance())
                UiPayloadBudget.check(DialogRequest.serializer(), request)
                val handle = host.show(request, ::cleanupFailed) { value ->
                    try { io.execute {
                        complete(runCatching {
                            check(selected == user()) { "用户已切换" }
                            UiPayloadBudget.check(DialogReply.serializer(), value)
                            if (value.error.isNotEmpty()) throw CapabilityUnavailable(value.error)
                            value
                        })
                    } } catch (t: RejectedExecutionException) { complete(Result.failure(t)) }
                }
                local.set(handle)
                // Once accepted, a failed cancellation is not a retirement acknowledgement.
                if (cancelled.get()) runCatching { handle.close() }.onFailure(::cleanupFailed)
            } catch (t: Throwable) { complete(Result.failure(t)) }
        }
        return AutoCloseable { cancelled.set(true); local.get()?.close() }
    }
    override fun close() { closed.set(true); queue.close(); host.whenClosed { io.shutdown() }; host.close() }
    fun awaitClosed(timeoutMs: Long) = io.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS) && host.isIdle()
}
