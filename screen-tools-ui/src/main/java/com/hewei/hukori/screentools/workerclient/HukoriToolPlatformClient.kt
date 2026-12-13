package com.hewei.hukori.screentools.workerclient

import android.os.Binder
import android.os.Build
import android.os.Handler
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.screentools.inspire.ManagedBitmap
import kotlinx.coroutines.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Per-session platform capability. Cancellation never discards a still-running capture owner. */
class HukoriToolPlatformClient(
    private val platform: IHukoriScreenToolPlatform,
    private val worker: HukoriToolGateway,
    private val io: Executor,
    private val ui: Handler,
    private val changed: () -> Unit,
    private val failed: (Throwable) -> Unit,
) : AutoCloseable {
    private val lock = Any()
    private val captures = LinkedHashMap<String, Capture>()
    private val failedOwners = LinkedHashSet<AutoCloseable>()
    private var closed = false
    private var calls = 0
    private var watch: IHukoriScreenToolSignal? = null
    private var watchRelease: CompletableDeferred<Unit>? = null
    val isRetired: Boolean get() = synchronized(lock) { closed && calls == 0 && captures.isEmpty() && watch == null && failedOwners.isEmpty() }
    private fun notifyChanged() { if (!ui.post(changed)) failed(IllegalStateException("工具平台 UI 线程已停止")) }
    private fun release(value: AutoCloseable?) {
        if (value == null) return
        try { value.close(); synchronized(lock) { failedOwners.remove(value) } }
        catch (error: Throwable) { synchronized(lock) { failedOwners.add(value) }; failed(error) }
    }
    private fun dispatch(block: () -> Unit, rejected: (Throwable) -> Unit) {
        synchronized(lock) { calls++ }
        try { io.execute {
            val identity = Binder.clearCallingIdentity()
            try { block() } catch (error: Throwable) { rejected(error) }
            finally { Binder.restoreCallingIdentity(identity); synchronized(lock) { calls-- }; notifyChanged() }
        } } catch (error: Throwable) { synchronized(lock) { calls-- }; rejected(error); notifyChanged() }
    }
    suspend fun capture(width: Int, height: Int): ManagedBitmap {
        ScreenToolImageLimits.bytes(width,height)
        var target: HukoriScreenToolFrame? = if (Build.VERSION.SDK_INT < 27) worker.allocateFrame(width,height) else null
        var owned: Capture? = null
        try {
            val frame = suspendCancellableCoroutine<HukoriScreenToolFrame> { continuation ->
                val ticket = Capture(UUID.randomUUID().toString(),width,height,target,continuation)
                synchronized(lock) {
                    check(!closed && captures.isEmpty()) { "已有截图仍在退出，请稍后重试" }
                    captures[ticket.id] = ticket
                }
                owned = ticket
                target = null
                continuation.invokeOnCancellation { ticket.cancel() }
                dispatch(ticket::send,ticket::notSent)
            }
            var bitmap: ManagedBitmap? = null
            try {
                withContext(worker.io) { bitmap = ManagedBitmap.from(frame.decode()) }
                return requireNotNull(bitmap).also { bitmap = null }
            } finally { release(bitmap); release(frame) }
        } finally {
            release(target)
            // excluded() must retain its hidden surfaces until the producer has
            // really exited, including a cancelled or lost-result capture.
            withContext(NonCancellable) { owned?.exited?.await() }
        }
    }
    private inner class Capture(val id: String, val width: Int, val height: Int,
                                private var target: HukoriScreenToolFrame?,
                                private val continuation: CancellableContinuation<HukoriScreenToolFrame>) {
        private val terminal = AtomicBoolean()
        private var sent = false
        private var sendDone = false
        private var retired = false
        private var cancelled = false
        val exited = CompletableDeferred<Unit>()
        private val deadline = Runnable { fail(CancellationException("截图结果超时，原请求不会重放")); cancel() }
        private val callback = object : IHukoriScreenToolFrameResult.Stub() {
            override fun complete(requestId: String, status: String, frame: HukoriScreenToolFrame?) {
                var owned: HukoriScreenToolFrame? = null
                try {
                    require(Binder.getCallingUid() == 1000 && requestId == id) { "截图回调身份不匹配" }
                    if (status == "OK") {
                        requireNotNull(frame)
                        require(frame.width == width && frame.height == height && !frame.memory.isMutable)
                        owned = frame.duplicate()
                        if (terminal.compareAndSet(false,true)) {
                            ui.removeCallbacks(deadline)
                            continuation.resume(requireNotNull(owned)) { _, abandoned, _ -> release(abandoned) }
                            owned = null
                        }
                    } else fail(IllegalStateException(status.take(2048)))
                } catch (error: Throwable) { fail(error) }
                finally {
                    release(owned)
                    // Local Binder arguments belong to the producer. A remote parcel
                    // gives this callback its own descriptor, which it must release.
                    if (Binder.getCallingPid() != android.os.Process.myPid()) release(frame)
                }
            }
            override fun retired(requestId: String) {
                require(Binder.getCallingUid() == 1000 && requestId == id)
                synchronized(this@Capture) { retired = true }
                fail(IllegalStateException("截图请求已退出但未交付结果"))
                settle()
            }
        }
        fun send() {
            try {
                if (synchronized(this) { cancelled }) { synchronized(this) { retired = true }; return }
                check(ui.postDelayed(deadline,15_000))
                synchronized(this) { sent = true }
                platform.capture(id,width,height,target,callback)
            } catch (error: Throwable) {
                fail(error)
                // An entered oneway transaction may have reached the producer. Keep its
                // owner until RETIRED or the authenticated host's Binder death.
                if (!synchronized(this) { sent }) synchronized(this) { retired = true }
                cancel()
            } finally {
                release(target); target = null
                synchronized(this) { sendDone = true }
                if (synchronized(this) { cancelled && sent && !retired }) cancelRemote()
                settle()
            }
        }
        fun notSent(error: Throwable) {
            release(target); target = null
            synchronized(this) { sendDone = true; retired = true }
            fail(error); settle()
        }
        private fun fail(error: Throwable) {
            if (terminal.compareAndSet(false,true)) { ui.removeCallbacks(deadline); continuation.resumeWithException(error) }
        }
        fun cancel() {
            val notify = synchronized(this) { cancelled = true; sent && sendDone && !retired }
            fail(CancellationException("截图已取消；等待捕获调用真实退出"))
            if (notify) cancelRemote()
        }
        private fun cancelRemote() = dispatch({ platform.cancelCapture(id) },failed)
        fun peerDied() { synchronized(this) { retired = true }; fail(IllegalStateException("截图后端已退出")); settle() }
        private fun settle() {
            if (synchronized(this) { retired && sendDone }) {
                ui.removeCallbacks(deadline)
                synchronized(lock) { captures.remove(id,this) }
                exited.complete(Unit)
            }
            notifyChanged()
        }
    }

    suspend fun nodes(): ScreenSnapshot {
        synchronized(lock) { check(!closed); calls++ }
        var buffer: HukoriScreenToolBuffer? = null
        try {
            buffer = worker.allocateBuffer(ScreenToolWorkerProtocol.MAX_NODE_BYTES)
            return withContext(worker.io) {
                val memory = requireNotNull(buffer)
                val count = platform.nodes(memory)
                require(count in 1..memory.size) { "节点快照长度无效" }
                memory.seal()
                val bytes = ByteArray(count)
                memory.read { it.at(0,bytes,count) }
                Wire.json.decodeFromString<ScreenSnapshot>(Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString())
            }
        } finally { release(buffer); synchronized(lock) { calls-- }; notifyChanged() }
    }
    private suspend fun <T> call(block: () -> T): T {
        synchronized(lock) { check(!closed); calls++ }
        try { return withContext(worker.io) { block() } }
        finally { synchronized(lock) { calls-- }; notifyChanged() }
    }
    suspend fun focusedApplication(): String = call { platform.focusedApplication() }
    suspend fun windowsRestored() {
        if (synchronized(lock) { watch != null && !closed }) call { platform.windowsRestored() }
    }
    suspend fun input(payload: JSONObject): JSONObject = call {
        val wire = payload.toString().also(ScreenToolWorkerProtocol::validatePayload)
        JSONObject(platform.input(wire))
    }
    suspend fun watch(packageName: String, block: () -> Unit) {
        synchronized(lock) { watchRelease }?.await()
        val initial = CompletableDeferred<Unit>()
        val callback = object : IHukoriScreenToolSignal.Stub() {
            override fun changed() {
                require(Binder.getCallingUid() == 1000)
                if (initial.complete(Unit)) return
                ui.post { if (!synchronized(lock) { closed } && synchronized(lock) { watch === this }) block() }
            }
        }
        synchronized(lock) { check(!closed && watch == null); watch = callback; calls++ }
        try {
            withContext(worker.io) { platform.watch(packageName, callback) }
            // Wait once for subscription initialization. The selector then captures
            // its sole link snapshot; every later source event invalidates it.
            withTimeout(5000) { initial.await() }
        }
        catch (error: Throwable) { unwatch(); throw error }
        finally { synchronized(lock) { calls-- }; if (synchronized(lock) { closed }) unwatch(); notifyChanged() }
    }
    fun unwatch() {
        val (selected, completion) = synchronized(lock) {
            val current = watch ?: return
            if (watchRelease != null) return
            current to CompletableDeferred<Unit>().also { watchRelease = it }
        }
        dispatch({
            platform.unwatch(selected)
            synchronized(lock) { if (watch === selected) watch = null; watchRelease = null }
            completion.complete(Unit)
        }, {
            synchronized(lock) { if (watchRelease === completion) watchRelease = null }
            completion.completeExceptionally(it); failed(it)
        })
    }
    /** Only the authenticated platform Binder death is evidence of all its resources exiting. */
    fun peerDied() {
        synchronized(lock) { watch = null; watchRelease?.complete(Unit); watchRelease = null; captures.values.toList() }.forEach { it.peerDied() }
        close()
    }
    override fun close() {
        synchronized(lock) { closed = true; captures.values.toList() }.forEach { it.cancel() }
        unwatch()
        synchronized(lock) { failedOwners.toList() }.forEach(::release)
        notifyChanged()
    }
}
