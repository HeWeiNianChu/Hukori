package com.hewei.hukori.hook

import android.content.Context
import android.graphics.Bitmap
import android.os.Binder
import android.os.Process
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import com.hewei.hukori.screenshot.*
import kotlinx.serialization.encodeToString
import org.json.JSONObject
import java.util.concurrent.Executor
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One authenticated user/display/session, borrowing the existing capture, input and node sources. */
internal class SystemScreenToolPlatform(
    private val context: Context,
    private val loader: ClassLoader,
    private val request: ScreenToolRequest,
    private val uid: Int,
    private val lifetime: RunToken,
    private val guard: () -> Unit,
    private val screen: ScreenContentEngine,
    private val input: InputRuntime,
    private val capturePlatform: () -> ScreenshotPlatformAccess,
    private val captureBackend: () -> CaptureBackend,
    private val io: Executor,
    private val report: (Throwable) -> Unit,
    private val changed: () -> Unit,
) : IHukoriScreenToolPlatform.Stub(), AutoCloseable {
    private val lock = Any()
    private val captures = LinkedHashMap<String, Capture>()
    private val failedOwners = LinkedHashSet<AutoCloseable>()
    private val watchLock = ReentrantLock()
    private class NodeWatch(val callback: IHukoriScreenToolSignal, val packageName: String) {
        val active = AtomicBoolean(true)
        val armed = AtomicBoolean()
        val invalidated = AtomicBoolean()
        var lease: AutoCloseable? = null
    }
    private var watch: NodeWatch? = null
    private val source = lazy { ApplicationInfoSource(context,SystemControlAccess(loader)) }
    private val sourceLock = Any()
    private var closed = false
    private var sourceClosed = false
    private var calls = 0
    val isRetired: Boolean get() = synchronized(lock) {
        closed && calls == 0 && captures.isEmpty() && failedOwners.isEmpty() && sourceClosed
    } && watchLock.withLock { watch == null }

    private fun authenticate() = require(Binder.getCallingUid() == uid) { "屏幕工具平台调用者不匹配" }
    private fun check() { synchronized(lock) { check(!closed) { "屏幕工具平台已关闭" } }; lifetime.check(); guard() }
    private fun release(value: AutoCloseable?) {
        if (value == null) return
        try { value.close(); synchronized(lock) { failedOwners.remove(value) } }
        catch (error: Throwable) { synchronized(lock) { failedOwners.add(value) }; report(error) }
    }
    private fun advance() {
        val finish = synchronized(lock) { closed && calls == 0 && captures.isEmpty() && !sourceClosed }
        if (finish) synchronized(sourceLock) {
            if (!sourceClosed) try { if (source.isInitialized()) source.value.close(); sourceClosed = true }
            catch (error: Throwable) { report(error) }
        }
        changed()
    }
    private fun dispatch(block: () -> Unit, rejected: (Throwable) -> Unit = report) {
        synchronized(lock) { calls++ }
        try { io.execute {
            val identity = Binder.clearCallingIdentity()
            try { block() } catch (error: Throwable) { rejected(error) }
            finally { Binder.restoreCallingIdentity(identity); synchronized(lock) { calls-- }; advance() }
        } } catch (error: Throwable) { synchronized(lock) { calls-- }; rejected(error); advance() }
    }
    private inline fun <T> call(block: () -> T): T {
        authenticate()
        return ownedCall(block)
    }
    private inline fun <T> ownedCall(block: () -> T): T {
        synchronized(lock) { check(!closed); calls++ }
        val identity = Binder.clearCallingIdentity()
        try { check(); return block() }
        finally { Binder.restoreCallingIdentity(identity); synchronized(lock) { calls-- }; advance() }
    }
    override fun nodes(target: HukoriScreenToolBuffer): Int {
        val remote = Binder.getCallingPid() != Process.myPid()
        var memory: HukoriScreenToolBuffer? = null
        try { return call {
            require(target.isMutable && target.size == ScreenToolWorkerProtocol.MAX_NODE_BYTES)
            memory = target.duplicate()
            val snapshot = awaitWindows(false, ScreenQuery(displayId=request.spec.displayId.toInt(),characterBounds=true,toolTextMetadata=true))
            check(snapshot.userId == request.userId && snapshot.displayId == request.spec.displayId.toInt())
            val bytes = Wire.json.encodeToString(snapshot).toByteArray(Charsets.UTF_8)
            require(bytes.size <= target.size) { "节点快照超过屏幕工具传输预算" }
            check()
            requireNotNull(memory).write { it.at(0,bytes,bytes.size) }
            requireNotNull(memory).seal()
            bytes.size
        } } finally { release(memory); if (remote) release(target) }
    }
    /** Initial sample + real window events, with a single cancellation/deadline wait. */
    private fun awaitWindows(visible: Boolean, query: ScreenQuery): ScreenSnapshot {
        val result = CompletableFuture<ScreenSnapshot>()
        val title = ScreenToolWorkerProtocol.windowTitle(request.id)
        val owner = screen.observe("tool-windows-${request.id}-${java.util.UUID.randomUUID()}", query) { snapshot ->
            if (snapshot.userId != request.userId || snapshot.displayId != request.spec.displayId.toInt()) return@observe
            val present = snapshot.windows.any { it.title == title }
            if (present == visible && snapshot.windows.isNotEmpty() && snapshot.issues.none { it.code in setOf("NO_WINDOWS", "SCREEN_OFF") })
                result.complete(snapshot)
        }
        try { return lifetime.awaitCompletion(result, TimeUnit.SECONDS.toNanos(5)).also { check() } }
        finally { release(owner) }
    }
    override fun focusedApplication(): String = call {
        synchronized(sourceLock) { source.value.foreground(request.userId,request.spec.displayId.toInt(),lifetime).orEmpty() }
    }
    override fun input(payload: String): String = call {
        ScreenToolWorkerProtocol.validatePayload(payload)
        val value = JSONObject(payload)
        val pkg = value.getString("package").also { require(it.isNotBlank() && it.length <= 255 && it != context.packageName) }
        val text = value.getString("text").also { require(it.length <= ScreenToolWorkerProtocol.MAX_TEXT_UNITS) }
        val activity = value.optString("activity").also { require(it.length <= 512) }
        val spec = InputActionSpec(InputActions.TEXT,InputMethod.AUTO,
            InputTargetSpec(kind=InputTargetKind.FOCUSED,displayId=request.spec.displayId.toInt(),packages=setOf(pkg),waitMs=10_000),
            text=text,operation=if (value.optBoolean("replace")) InputTextOperation.REPLACE else InputTextOperation.INSERT,
            editorAction=if (value.optBoolean("enter")) "ENTER" else "NONE")
        // Reuses the display FIFO and node identity checks; never inject into an arbitrary
        // newly-focused app. The input runtime owns any work still retiring after its result.
        val target = InputTargetGuard { operation -> ownedCall {
                operation.check()
                val current = synchronized(sourceLock) { source.value.focusedActivity(request.userId,request.spec.displayId.toInt(),operation) }
                ScreenToolInputTarget.matches(current,pkg,activity)
        } }
        val result = input.executeAndWait(spec,lifetime,target,15_000)
        JSONObject().put("accepted",true).put("result",JSONObject.wrap(result)).toString()
    }
    override fun watch(packageName: String, callback: IHukoriScreenToolSignal) = call {
        require(packageName.isNotBlank() && packageName.length <= 255 && packageName != "com.hewei.hukori")
        val selected = watchLock.withLock {
            check(watch == null) { "屏幕工具已经订阅节点变化" }
            val next = NodeWatch(callback, packageName)
            val ownPackage = if (request.spec.host == ScreenToolHost.SYSTEM_SERVER) "android" else "com.hewei.hukori"
            next.lease = screen.observeChanges("screen-tool-${request.id}", ScreenQuery(displayId=request.spec.displayId.toInt())) { change ->
                val sourceChanged = change.packageName == packageName ||
                    change.eventType == 32 && change.packageName.isNotEmpty() && change.packageName != ownPackage ||
                    next.armed.get() && change.resynchronize && change.packageName.isEmpty()
                if (sourceChanged) invalidate(next)
            }
            watch = next
            next
        }
        // Initialization is distinct from source notifications; neither needs a full read.
        dispatch({ if (selected.active.get()) callback.changed() })
    }
    private fun invalidate(selected: NodeWatch) {
        if (!selected.active.get() || !selected.invalidated.compareAndSet(false, true)) return
        dispatch({ if (selected.active.get() && !synchronized(lock) { closed }) selected.callback.changed() })
    }
    override fun windowsRestored() = call {
        val selected = watchLock.withLock { watch } ?: return@call
        // Do not mistake our hide/restore for a change of the target app. Content
        // events are observed from registration; global window invalidation is armed
        // only after WMS has actually restored this session's accessible window.
        awaitWindows(true, ScreenQuery(displayId=request.spec.displayId.toInt(),maxNodes=1,projection=ScreenProjection.TEXT))
        if (selected.active.get()) {
            selected.armed.set(true)
            val current = synchronized(sourceLock) { source.value.foreground(request.userId,request.spec.displayId.toInt(),lifetime) }
            if (current != selected.packageName) invalidate(selected)
        }
    }
    override fun unwatch(callback: IHukoriScreenToolSignal) {
        authenticate()
        val identity = Binder.clearCallingIdentity()
        try { watchLock.withLock {
            val value = watch
            if (value != null && value.callback.asBinder() == callback.asBinder()) {
                value.active.set(false); value.lease?.close(); watch = null
            }
        } } finally { Binder.restoreCallingIdentity(identity); advance() }
    }

    override fun capture(requestId: String, width: Int, height: Int, target: HukoriScreenToolFrame?, callback: IHukoriScreenToolFrameResult) {
        val remote = Binder.getCallingPid() != Process.myPid()
        var frame: HukoriScreenToolFrame? = null
        try {
            authenticate(); check(); ScreenToolWorkerProtocol.validateId(requestId); ScreenToolImageLimits.bytes(width,height)
            if (target != null) {
                require(target.width == width && target.height == height && target.memory.isMutable)
                frame = target.duplicate()
            }
            val entry = Capture(requestId,width,height,frame,callback)
            synchronized(lock) { check(!closed && captures.isEmpty()); captures[requestId] = entry }
            frame = null
            dispatch(entry::start,entry::failedBeforeStart)
        } catch (error: Throwable) {
            release(frame)
            val identity = Binder.clearCallingIdentity()
            try { callback.complete(requestId,"ERROR: ${error.message.orEmpty().take(2000)}",null); callback.retired(requestId) }
            catch (transport: Throwable) { report(transport) }
            finally { Binder.restoreCallingIdentity(identity) }
        } finally { if (remote) release(target) }
    }
    override fun cancelCapture(requestId: String) {
        authenticate()
        synchronized(lock) { captures[requestId] }?.cancel()
    }
    private inner class Capture(val id: String, val width: Int, val height: Int,
                                private var frame: HukoriScreenToolFrame?, private val callback: IHukoriScreenToolFrameResult) {
        private val targets = LinkedHashSet<ScreenshotCaptureTarget>()
        private val terminal = AtomicBoolean()
        @Volatile private var cancelled = false
        private var completed = false
        private var submitting = false
        private var draining = false
        fun start() {
            try {
                check(); check(!cancelled)
                val backend = captureBackend()
                val access = capturePlatform()
                val caps = access.capabilities(backend.capabilities)
                val spec = caps.resolveProtectedContent(ScreenshotSpec(displayId=request.spec.displayId))
                caps.validate(spec)
                var target = access.target(spec,caps).also { targets.add(it) }
                require(target.sourceWidth == width && target.sourceHeight == height) { "显示屏尺寸已改变，请重新框选" }
                val rect = ScreenshotRect(0,0,width,height)
                if (caps.legacyGraphicBuffer) target = LegacyScreenshotCapture.prepare(loader).capture(target,rect,spec).also { targets.add(it) }
                synchronized(this) { submitting = true }
                backend.capture(target,rect,spec,{ check(); check(!cancelled) }) { result ->
                    val error = result.exceptionOrNull()
                    if (error is CaptureSubmissionUnknown) { emit("UNKNOWN: ${error.message.orEmpty().take(2000)}",null); return@capture }
                    var bitmap: Bitmap? = result.getOrNull()
                    try {
                        if (error != null) throw error
                        check(); check(!cancelled)
                        val original = requireNotNull(bitmap)
                        require(original.width == width && original.height == height)
                        if (original.config == Bitmap.Config.HARDWARE) {
                            bitmap = requireNotNull(original.copy(Bitmap.Config.ARGB_8888,false)) { "截图无法读回" }
                            original.recycle()
                        }
                        val pixels = requireNotNull(bitmap)
                        if (frame == null) frame = HukoriScreenToolFrame.pack(pixels) { error("API26 需要应用分配传输缓冲区") }
                        else requireNotNull(frame).write(pixels)
                        emit("OK",frame)
                    } catch (failure: Throwable) { emit("ERROR: ${failure.message.orEmpty().take(2000)}",null) }
                    finally { bitmap?.recycle(); synchronized(this) { completed = true }; retire() }
                }
            } catch (error: Throwable) {
                if (error is ScreenshotCaptureTarget.AcquisitionException) targets.add(error.owned)
                emit("ERROR: ${error.message.orEmpty().take(2000)}",null)
                synchronized(this) { completed = true }
            } finally { synchronized(this) { submitting = false }; retire() }
        }
        fun failedBeforeStart(error: Throwable) { emit("ERROR: ${error.message.orEmpty().take(2000)}",null); synchronized(this) { completed = true }; retire() }
        fun cancel() { cancelled = true; emit("CANCELLED",null) }
        private fun emit(status: String, pixels: HukoriScreenToolFrame?) {
            if (!terminal.compareAndSet(false,true)) return
            val identity = Binder.clearCallingIdentity()
            try { callback.complete(id,status,pixels) } catch (error: Throwable) { report(error) }
            finally { Binder.restoreCallingIdentity(identity) }
        }
        private fun retire() {
            synchronized(this) { if (!completed || submitting || draining) return; draining = true }
            try {
                var failure: Throwable? = null
                fun clean(block: () -> Unit) { try { block() } catch (error: Throwable) { if (failure == null) failure = error else failure!!.addSuppressed(error) } }
                clean { frame?.close(); frame = null }
                targets.toList().forEach { owner -> clean { owner.close(); targets.remove(owner) } }
                if (failure != null) { report(requireNotNull(failure)); return }
                synchronized(lock) { captures.remove(id,this) }
                val identity = Binder.clearCallingIdentity()
                try { callback.retired(id) } catch (error: Throwable) { report(error) }
                finally { Binder.restoreCallingIdentity(identity) }
            } finally { synchronized(this) { draining = false }; advance() }
        }
        fun retryClose() { cancel(); retire() }
    }
    override fun close() {
        synchronized(lock) { closed = true; captures.values.toList() }.forEach { it.retryClose() }
        lifetime.cancelled = true
        dispatch({ watchLock.withLock { watch?.let { it.active.set(false); it.lease?.close() }; watch = null } })
        synchronized(lock) { failedOwners.toList() }.forEach(::release)
        advance()
    }
}
