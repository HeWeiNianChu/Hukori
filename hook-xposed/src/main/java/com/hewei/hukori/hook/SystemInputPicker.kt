package com.hewei.hukori.hook

import android.os.*
import com.hewei.hukori.dialog.HukoriPickerSession
import com.hewei.hukori.dialog.SystemDialogHost
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean

/** One local picker, one editor client. Node snapshots stay typed within system_server. */
internal class SystemInputPicker(private val user: () -> Int, private val screen: ScreenContentEngine,
    private val host: SystemDialogHost, private val windows: HukoriWindowFactory, private val ui: HukoriRuntimeUi,
    private val appearance: () -> AppearancePreferences = { AppearancePreferences() }) : AutoCloseable {
    private val lock = Any()
    private val io = ThreadPoolExecutor(2, 2, 10, TimeUnit.SECONDS, ArrayBlockingQueue(8),
        { r -> ui.worker("hukori-picker", r) }).apply { allowCoreThreadTimeOut(true) }
    private val timers = ScheduledThreadPoolExecutor(1) { r -> ui.worker("hukori-picker-deadline", r) }
        .apply { removeOnCancelPolicy = true; setKeepAliveTime(10, TimeUnit.SECONDS); allowCoreThreadTimeOut(true) }
    private var active: Request? = null
    private var closed = false
    private inner class Request(val id: String, val userId: Int, val spec: InputPickRequest, val callback: IHukoriPickResult) {
        val token = RunToken().apply { deadlineNanos = System.nanoTime() + TimeUnit.MINUTES.toNanos(3) }
        val done = AtomicBoolean(); val capturing = AtomicBoolean(); val retired = AtomicBoolean()
        val death = IBinder.DeathRecipient { finish(this, InputPickReply(cancelled = true, error = "编辑会话已结束")) }
        @Volatile var timeout: ScheduledFuture<*>? = null
    }
    fun isIdle() = synchronized(lock) { active == null } && io.activeCount == 0 && io.queue.isEmpty()
    fun start(raw: String, callback: IHukoriPickResult): String {
        ui.checkReady()
        require(raw.length <= 8192); DictionaryValues.checkJsonDepth(raw, 16)
        val spec = Wire.json.decodeFromString<InputPickRequest>(raw); require(spec.displayId >= 0)
        windows.requireType(2038, RuntimeWindowQuery(RuntimeWindowPurpose.INPUT_PICKER, spec.displayId))
        val request = synchronized(lock) {
            check(!closed); check(active == null) { "已有屏幕拾取正在进行或清理" }
            Request(UUID.randomUUID().toString(), user(), spec, callback).also { active = it }
        }
        var accepted = false
        try {
            callback.asBinder().linkToDeath(request.death, 0)
            request.timeout = timers.schedule({ finish(request, InputPickReply(cancelled = true, error = "拾取已超时")) }, 3, TimeUnit.MINUTES)
            val session = object : HukoriPickerSession {
                private fun valid(id: String) {
                    check(id == request.id && !request.done.get() && user() == request.userId); request.token.check()
                }
                override fun capture(id: String, complete: (Result<ScreenSnapshot>) -> Unit) {
                    valid(id); check(request.capturing.compareAndSet(false, true)) { "屏幕读取尚未结束" }
                    try { io.execute {
                        try { complete(runCatching {
                            valid(id)
                            val snapshot = screen.read(ScreenQuery(displayId = spec.displayId, maxNodes = 10000), request.token)
                            valid(id); UiPayloadBudget.check(ScreenSnapshot.serializer(), snapshot)
                            snapshot
                        }) } finally { request.capturing.set(false); retireIfDone(request) }
                    } } catch (t: Throwable) { request.capturing.set(false); retireIfDone(request); throw t }
                }
                override fun complete(id: String, reply: InputPickReply) { if (id == request.id) finish(request, reply, dismiss = false) }
                override fun retired(id: String) { if (id == request.id) { request.retired.set(true); retireIfDone(request) } }
            }
            host.pick(request.id, spec.copy(userId = request.userId), session, appearance())
            accepted = true
            if (request.done.get()) { request.timeout?.cancel(false); host.dismissPick(request.id) }
            return request.id
        } catch (t: Throwable) {
            finish(request, InputPickReply(cancelled = true, error = t.message.orEmpty()))
            // If no window was accepted the renderer may have no retirement callback.
            if (!accepted) { request.retired.set(true); retireIfDone(request) }
            throw t
        }
    }
    fun cancel(id: String) { synchronized(lock) { active?.takeIf { it.id == id } }?.let { finish(it, InputPickReply(cancelled = true)) } }
    fun reset(reason: String = "用户已切换") { synchronized(lock) { active }?.let { finish(it, InputPickReply(cancelled = true, error = reason)) } }
    private fun retireIfDone(request: Request) {
        if (request.done.get() && request.retired.get() && !request.capturing.get()) synchronized(lock) { if (active === request) active = null }
    }
    private fun finish(request: Request, reply: InputPickReply, dismiss: Boolean = true) {
        if (!request.done.compareAndSet(false, true)) return
        request.token.cancelled = true; request.timeout?.cancel(false)
        runCatching { request.callback.asBinder().unlinkToDeath(request.death, 0) }
        if (dismiss) runCatching { host.dismissPick(request.id) }
        try { io.execute { runCatching {
            UiPayloadBudget.check(InputPickReply.serializer(), reply, 65536)
            request.callback.complete(request.id, Wire.json.encodeToString(reply))
        } } } catch (t: RejectedExecutionException) { android.util.Log.e("HukoriPicker", "Reply worker unavailable", t) }
        retireIfDone(request)
    }
    override fun close() { synchronized(lock) { closed = true }; reset("拾取宿主已退出"); timers.shutdown(); io.shutdown() }
    fun awaitClosed(timeoutMs: Long) = io.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS) && timers.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS) && isIdle()
}
