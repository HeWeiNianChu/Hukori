package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import java.io.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

interface GestureLibraryPort {
    fun temporary(user: Int): File
    fun save(user: Int, name: String, file: File): GestureMetadata
    /** Immutable, task-owned file. The caller deletes it, including after cancellation. */
    fun materialize(user: Int, id: String): Pair<GestureMetadata, File>
}
interface GestureCaptureSink {
    fun motion(motion: GestureMotion, geometry: GestureGeometry)
    fun boundary(geometry: GestureGeometry)
    fun stop(save: Boolean, reason: String = "STOPPED")
    fun begin()
    fun failure(error: Throwable)
}
interface GestureRecordingSession : AutoCloseable {
    fun recording()
    /** Returns only when this session's listener and windows have actually been removed. */
    override fun close()
}
interface GesturePlaybackSession : AutoCloseable {
    fun geometry(): GestureGeometry
    suspend fun awaitGeometry(expected: GestureGeometry, timeoutMs: Long): GestureGeometry
    /** WAIT_FOR_RESULT; false is rejection, exceptions may mean unknown submission. */
    fun inject(motion: GestureMotion): Boolean
}
/** Even a partially initialized session remains owned until its cleanup really succeeds. */
class GesturePreparationFailure(val resource: AutoCloseable, cause: Throwable) : RuntimeException(cause.message, cause)
interface GesturePlatform : AutoCloseable {
    fun ensureAvailable() {}
    fun isIdle(): Boolean = true
    fun nowMs(): Long
    fun openRecording(user: Int, spec: GestureSpec, armed: Boolean, sink: GestureCaptureSink): GestureRecordingSession
    fun openPlayback(user: Int, displayId: Int, touched: () -> Unit, failed: (Throwable) -> Unit): GesturePlaybackSession
    override fun close() {}
}

/** Fixed production budgets; smaller budgets let host tests exercise the same cutoff paths. */
data class GestureRecordingLimits(
    val durationMs: Long = GestureLimits.DURATION_MS,
    val samples: Int = GestureLimits.SAMPLES,
    val bytes: Long = GestureLimits.BYTES,
    val queueBytes: Int = GestureLimits.QUEUE_BYTES,
) {
    init {
        require(durationMs in 1..GestureLimits.DURATION_MS && samples in 2..GestureLimits.SAMPLES)
        require(bytes in 12288..GestureLimits.BYTES && queueBytes in 512..GestureLimits.QUEUE_BYTES)
    }
}

/** One current-user recording. Completing the start action does not own the session lifetime. */
class GestureRuntime(
    private val inputs: InputRuntime,
    private val platform: GesturePlatform,
    private val library: GestureLibraryPort,
    private val user: () -> Int,
    private val limits: GestureRecordingLimits = GestureRecordingLimits(),
) : AutoCloseable {
    private val lock = Any()
    private val workerHere = ThreadLocal<Boolean>()
    private val io = ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(64), { task ->
        Thread({ workerHere.set(true); try { task.run() } finally { workerHere.remove() } }, "hukori-gesture-store").apply { isDaemon = true }
    }).apply { allowCoreThreadTimeOut(true) }
    private val timers = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "hukori-gesture-limit").apply { isDaemon = true } }.apply {
        removeOnCancelPolicy = true
        setKeepAliveTime(10, TimeUnit.SECONDS)
        allowCoreThreadTimeOut(true)
    }
    @Volatile private var closed = false
    private var current: Recording? = null
    private var lastFailure: Pair<Int, String>? = null
    private val replays = HashSet<Replay>()
    private var disposing = false
    private var retired = CompletableFuture<Unit>()

    private class Recording(val userId: Int, val spec: GestureSpec, val reservation: AutoCloseable, val armed: Boolean) {
        val id = UUID.randomUUID().toString()
        var phase = "STARTING"
        var accepting = false
        var beginRequested = false
        var stroke = false
        var pendingGeometry: GestureGeometry? = null
        var ingressSegments = 0
        var firstTime: Long? = null
        var ingressSamples = 0
        var queuedBytes = 0
        var inFlightBytes = 0
        var draining = false
        val queue = ArrayDeque<GesturePacket>()
        val started = CompletableFuture<Any?>()
        var stopped = CompletableFuture<Any?>()
        var save = true
        var reason = "STOPPED"
        var truncated = false
        var error: Throwable? = null
        var writeFailed = false
        var finalized = false
        var saved: GestureMetadata? = null
        var session: GestureRecordingSession? = null
        var timer: ScheduledFuture<*>? = null
        var file: File? = null
        var stream: FileOutputStream? = null
        var writer: GestureCodec.Writer? = null
        val validator = GestureValidator()
        var events = 0
        var samples = 0
        var active: GestureMotion? = null
        var origin: Long? = null
        var lastTime = 0L
        var writtenGeometry: GestureGeometry? = null
        var reservationReleased = false
    }
    private class Replay(val token: RunToken, val userId: Int) {
        var session: GesturePlaybackSession? = null
        var file: File? = null
        var executing = true
        // Accessed only by the action worker, then by explicit retirement after executing=false.
        fun release() {
            var failure: Throwable? = null
            try { session?.close(); session = null } catch (t: Throwable) { failure = t }
            try { file?.let { check(!it.exists() || it.delete()) { "回放临时文件未能清理" } }; file = null }
            catch (t: Throwable) { if (failure == null) failure = t else failure.addSuppressed(t) }
            failure?.let { throw it }
        }
    }

    /** Explicit manager query may prepare the binding; hot conditions reuse preparation below. */
    fun state(): GestureState { platform.ensureAvailable(); return snapshot() }
    private fun snapshot(): GestureState = synchronized(lock) {
        check(!closed) { "手势后端已关闭" }
        val owner = user()
        current?.takeIf { it.userId == owner }?.let {
            GestureState(it.phase, it.id, it.spec.displayId, it.spec.name, it.accepting, it.error?.message.orEmpty().take(512))
        } ?: lastFailure?.takeIf { it.first == owner }?.let { GestureState(phase = "FAILED", error = it.second) } ?: GestureState()
    }
    fun isIdle(): Boolean = synchronized(lock) { current == null && replays.isEmpty() } && platform.isIdle()
    fun register(handlers: CapabilityHandlers, host: RuntimeHost) {
        GestureCapabilities.providers.forEach { id -> handlers.registerPrepared(id, { node ->
            GestureCapabilities.parse(node, deferred = true)
            if (id == GestureCapabilities.RECORDING) platform.ensureAvailable()
            PreparedScript { bindings, token ->
                token.check(); host.checkScope(token.executionScope)
                if (id == GestureCapabilities.RECORDING) {
                    val state = snapshot()
                    check(state.phase != "FAILED") { "手势状态不可用：${state.error}" }
                    state.recording
                } else execute(GestureCapabilities.resolve(node, RuntimeInputReferences(host, bindings)), token)
            }
        }, ConditionHandler { value -> check(value is Boolean) { "手势动作不能用于条件" }; value }) }
    }
    fun execute(spec: GestureSpec, parent: RunToken = RunToken(), armed: Boolean = false): PendingAction {
        parent.check()
        if (spec.provider == GestureCapabilities.PLAY) return play(spec, parent)
        val future = synchronized(lock) {
            check(!closed)
            val active = current
            check(active == null || active.userId == user()) { "BUSY: 上一用户录制正在收尾" }
            when (spec.provider) {
                GestureCapabilities.START -> if (active == null) startLocked(spec, armed) else {
                    check(active.spec.displayId == spec.displayId && active.phase in setOf("RECORDING", "ARMED")) {
                        "BUSY: 已有录制正在启动、收尾或使用另一显示屏"
                    }
                    CompletableFuture.completedFuture<Any?>(result(active, active.phase))
                }
                GestureCapabilities.STOP -> {
                    val r = active ?: error("NOT_RECORDING: 当前没有手势录制")
                    requireSession(spec, r)
                    if (r.phase == "FAILED") {
                        r.stopped = CompletableFuture()
                        r.phase = "STOPPING"
                        io.execute { finish(r) } // Explicit retry of retained cleanup only; never save twice.
                    } else finishLocked(r, spec.save, "STOPPED", false)
                    r.stopped
                }
                GestureCapabilities.TOGGLE -> if (active == null) startLocked(spec, armed) else {
                    check(active.phase in setOf("RECORDING", "ARMED") && active.spec.displayId == spec.displayId) { "BUSY: 录制正在启动、收尾或使用另一显示屏" }
                    requireSession(spec, active)
                    finishLocked(active, spec.save, "STOPPED", false)
                    active.stopped
                }
                else -> error("未知手势动作")
            }
        }
        val cancel = {
            val r = synchronized(lock) { current?.takeIf { it.started === future } }
            if (r != null && r.started.completeExceptionally(CancellationException("录制准备已取消"))) {
                synchronized(lock) { if (current === r) finishLocked(r, false, "CANCELLED", false) }
            }
            Unit
        }
        val cancellation = parent.onCancellation(cancel)
        future.whenComplete { _, _ -> cancellation.close() }
        return PendingAction(future, cancel)
    }
    private fun requireSession(spec: GestureSpec, r: Recording) {
        check(spec.sessionId.isEmpty() || spec.sessionId == r.id) { "STALE_SESSION: 录制会话已变化" }
    }
    private fun startLocked(spec: GestureSpec, armed: Boolean): CompletableFuture<Any?> {
        val r = Recording(user(), spec, inputs.reserveRecording(spec.displayId), armed)
        current = r
        try { io.execute { initialize(r) } }
        catch (t: Throwable) { current = null; r.reservation.close(); throw t }
        return r.started
    }
    private fun initialize(r: Recording) {
        try {
            platform.ensureAvailable()
            r.file = library.temporary(r.userId)
            r.stream = FileOutputStream(r.file)
            r.writer = GestureCodec.Writer(BufferedOutputStream(r.stream))
            r.session = platform.openRecording(r.userId, r.spec, r.armed, object : GestureCaptureSink {
                override fun motion(motion: GestureMotion, geometry: GestureGeometry) = ingress(r, motion, geometry)
                override fun boundary(geometry: GestureGeometry) = synchronized(lock) {
                    if (current === r && r.accepting) boundaryLocked(r, geometry)
                    Unit
                }
                override fun stop(save: Boolean, reason: String) = synchronized(lock) {
                    if (current === r) finishLocked(r, save, reason, reason != "STOPPED")
                    Unit
                }
                override fun begin() {
                    val activate = synchronized(lock) {
                        if (current !== r) false
                        else if (r.phase == "STARTING") { r.beginRequested = true; false }
                        else if (r.phase == "ARMED") { r.phase = "RECORDING"; r.accepting = true; armLimitLocked(r); true }
                        else false
                    }
                    if (activate) runCatching { r.session?.recording() }.onFailure(::failure)
                }
                override fun failure(error: Throwable) = synchronized(lock) {
                    if (current === r && r.phase !in setOf("STOPPING", "FAILED")) {
                        r.error = error
                        finishLocked(r, true, "SOURCE_FAILED", true)
                    }
                    Unit
                }
            })
            val started = synchronized(lock) {
                if (current !== r || r.phase == "STOPPING") throw CancellationException("录制准备已取消")
                check(user() == r.userId && !closed) { "录制用户或宿主已退出" }
                r.phase = if (r.armed && !r.beginRequested) "ARMED" else "RECORDING"
                r.accepting = r.phase == "RECORDING"
                lastFailure = null
                armLimitLocked(r) // One deadline also bounds a forgotten armed window.
                result(r, r.phase)
            }
            if (r.beginRequested) r.session?.recording()
            // Completing a future may run arbitrary consumers. Never do it under the manager lock.
            r.started.complete(started)
        } catch (t: Throwable) {
            if (t is GesturePreparationFailure) r.session = t.resource as GestureRecordingSession
            synchronized(lock) {
                if (r.error == null && t !is CancellationException) r.error = t
                finishLocked(r, false, "START_FAILED", false)
            }
            r.started.completeExceptionally(t)
        }
    }
    private fun armLimitLocked(r: Recording) {
        r.timer?.cancel(false)
        r.timer = timers.schedule({ synchronized(lock) {
            if (current === r) finishLocked(r, true, "TIME_LIMIT", true)
        } }, limits.durationMs, TimeUnit.MILLISECONDS)
    }
    /** Counts the synthetic contact end as well as real samples; always leaves room to finish. */
    private fun boundaryLocked(r: Recording, geometry: GestureGeometry): Boolean {
        if (r.pendingGeometry != geometry && ++r.ingressSegments > 4096) {
            finishLocked(r, true, "SEGMENT_LIMIT", true); return false
        }
        if (r.stroke) { r.ingressSamples++; r.stroke = false }
        r.pendingGeometry = geometry
        return enqueueLocked(r, GesturePacket.Geometry(geometry), 64)
    }
    private fun ingress(r: Recording, m: GestureMotion, geometry: GestureGeometry) = synchronized(lock) {
        if (current !== r || !r.accepting || r.userId != user()) return@synchronized
        if (geometry != r.pendingGeometry && !boundaryLocked(r, geometry)) return@synchronized
        if (m.phase != 0 && !r.stroke) return@synchronized // Never begin midway through a physical contact.
        val origin = r.firstTime ?: m.downMs
        if (m.timeMs - origin > limits.durationMs) {
            finishLocked(r, true, "TIME_LIMIT", true); return@synchronized
        }
        val remainsPressed = m.phase != 1 && m.phase != 3
        if (r.ingressSamples + m.samples.size + (if (remainsPressed) 1 else 0) > limits.samples) {
            finishLocked(r, true, "SAMPLE_LIMIT", true); return@synchronized
        }
        if (enqueueLocked(r, GesturePacket.Motion(m), m.retainedBytes)) {
            r.firstTime = origin
            r.ingressSamples += m.samples.size
            r.stroke = remainsPressed
        }
    }
    private fun enqueueLocked(r: Recording, packet: GesturePacket, bytes: Int): Boolean {
        if (r.queuedBytes + bytes > limits.queueBytes) {
            finishLocked(r, true, "QUEUE_LIMIT", true); return false
        }
        r.queue.addLast(packet)
        r.queuedBytes += bytes
        if (!r.draining) { r.draining = true; io.execute { drain(r) } }
        return true
    }
    private fun finishLocked(r: Recording, save: Boolean, reason: String, truncated: Boolean) {
        if (r.phase == "STOPPING" || r.phase == "FAILED") return
        r.accepting = false
        r.phase = "STOPPING"
        r.save = save
        r.reason = reason
        r.truncated = truncated
        r.timer?.cancel(false); r.timer = null
        io.execute { finish(r) }
    }
    private fun append(r: Recording, packet: GesturePacket) {
        r.validator.accept(packet)
        requireNotNull(r.writer).append(packet)
    }
    private fun cancelContact(r: Recording) {
        r.active?.let {
            append(r, GesturePacket.Motion(it.cancel(r.lastTime)))
            r.events++; r.samples++; r.active = null
        }
    }
    private fun clearQueueLocked(r: Recording) { r.queue.clear(); r.queuedBytes = r.inFlightBytes }
    private fun drain(r: Recording) {
        try {
            while (true) {
                val packet = synchronized(lock) {
                    r.queue.removeFirstOrNull()?.also {
                        r.inFlightBytes = if (it is GesturePacket.Motion) it.value.retainedBytes else 64
                    } ?: run { r.draining = false; null }
                } ?: break
                try {
                    when (packet) {
                        is GesturePacket.Geometry -> {
                            cancelContact(r)
                            if (r.writtenGeometry != packet.value) {
                                r.writtenGeometry = packet.value
                                if (r.events > 0) append(r, packet)
                            }
                        }
                        is GesturePacket.Motion -> {
                            // A conservative prefix bound leaves room for a 32-pointer CANCEL and End.
                            val encoded = GestureCodec.encode(packet).size
                            if (requireNotNull(r.writer).bytes + encoded + 8192 > limits.bytes) {
                                synchronized(lock) {
                                    clearQueueLocked(r); r.draining = false
                                    r.reason = "BYTE_LIMIT"; r.truncated = true
                                    finishLocked(r, true, "BYTE_LIMIT", true)
                                }
                                break
                            }
                            if (r.origin == null) {
                                r.origin = packet.value.downMs
                                append(r, GesturePacket.Geometry(requireNotNull(r.writtenGeometry)))
                            }
                            val m = packet.value.shifted(requireNotNull(r.origin))
                            append(r, GesturePacket.Motion(m))
                            r.lastTime = m.timeMs; r.events++; r.samples += m.samples.size; r.active = m.activeAfter()
                        }
                        is GesturePacket.End -> error("结束标记只由写入者产生")
                    }
                } finally {
                    synchronized(lock) { r.queuedBytes -= r.inFlightBytes; r.inFlightBytes = 0 }
                }
            }
        } catch (t: Throwable) {
            synchronized(lock) {
                clearQueueLocked(r); r.draining = false; r.error = t; r.writeFailed = true
                r.save = false; r.reason = "WRITE_FAILED"; r.truncated = true
                finishLocked(r, false, "WRITE_FAILED", true)
            }
        }
    }
    private fun finish(r: Recording) {
        var failure: Throwable? = null
        fun attempt(block: () -> Unit) {
            try { block() } catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) }
        }
        attempt { r.session?.close(); r.session = null }
        if (!r.finalized) {
            drain(r)
            val save = synchronized(lock) { r.save && !r.writeFailed }
            attempt {
                if (r.events > 0 && save) {
                    cancelContact(r)
                    append(r, GesturePacket.End(r.reason, r.truncated)); r.validator.finish()
                    r.writer?.flush(); r.stream?.fd?.sync()
                    r.writer?.close(); r.writer = null; r.stream = null
                    r.saved = library.save(r.userId, r.spec.name, requireNotNull(r.file))
                }
            }
            // A failed/unknown commit is never retried by cleanup, nor published twice.
            r.finalized = true
        }
        attempt { r.writer?.close(); r.writer = null; r.stream?.close(); r.stream = null }
        attempt { r.file?.let { check(!it.exists() || it.delete()) { "录制临时文件未能清理" } }; r.file = null }
        if (r.writeFailed && failure == null) failure = r.error
        if (r.session == null && r.writer == null && r.stream == null && r.file == null) {
            attempt { if (!r.reservationReleased) { r.reservation.close(); r.reservationReleased = true } }
        }
        val stopped: CompletableFuture<Any?>
        synchronized(lock) {
            val released = r.reservationReleased && r.session == null && r.writer == null && r.stream == null && r.file == null
            if (released) { if (current === r) current = null }
            else { r.phase = "FAILED"; r.error = failure ?: r.error }
            (failure ?: r.error)?.let { if (user() == r.userId) lastFailure = r.userId to (it.message ?: it.javaClass.simpleName).take(512) }
            stopped = r.stopped
            if (closed && !released) retired.completeExceptionally(failure ?: IllegalStateException("录制资源尚未释放"))
        }
        r.started.completeExceptionally(CancellationException("录制在就绪前结束"))
        if (failure != null) stopped.completeExceptionally(failure!!)
        else stopped.complete(result(r, if (r.saved != null) "SAVED" else if (r.events == 0) "EMPTY" else "DISCARDED", r.saved))
        disposeIfIdle()
    }
    private fun result(r: Recording, status: String, m: GestureMetadata? = null): Map<String, Any?> = mapOf(
        "status" to status, "sessionId" to r.id, "gestureId" to m?.id,
        "durationMs" to (m?.durationMs ?: r.lastTime), "samples" to (m?.samples ?: r.samples),
        "events" to (m?.events ?: r.events), "reason" to r.reason, "truncated" to r.truncated,
        "error" to r.error?.message.orEmpty().take(512),
    )
    private fun play(spec: GestureSpec, parent: RunToken): PendingAction {
        val owner = user()
        return inputs.executeOnDisplay(spec.displayId, parent) { token, reportFailure ->
            val replay = Replay(token, owner)
            synchronized(lock) { check(!closed && user() == owner); replays += replay }
            var pressed: GestureMotion? = null
            var accepted = 0
            val physical = AtomicBoolean()
            val sourceFailure = AtomicReference<Throwable?>()
            var primary: Throwable? = null
            try {
                token.check()
                val (metadata, file) = library.materialize(owner, spec.gestureId)
                replay.file = file
                val summary = file.inputStream().buffered().use(GestureCodec::validate)
                require(summary == GestureSummary(metadata.geometry, metadata.durationMs, metadata.samples,
                    metadata.events, metadata.segments, metadata.reason, metadata.truncated)) { "手势元数据与内容不符" }
                token.check(); check(user() == owner)
                val bound = platform.openPlayback(owner, spec.displayId,
                    { physical.set(true); token.cancelled = true },
                    { sourceFailure.compareAndSet(null, it); token.cancelled = true })
                replay.session = bound
                var geometry: GestureGeometry? = null
                var origin = platform.nowMs()
                var segment = 0
                GestureCodec.Reader(file.inputStream().buffered()).use { reader -> while (true) {
                    token.check(); check(user() == owner && !closed)
                    when (val packet = reader.next() ?: break) {
                        is GesturePacket.Geometry -> {
                            geometry = packet.value; segment++
                            if (spec.fit == GestureFit.ORIGINAL && bound.geometry() != packet.value) {
                                require(segment > 1) { "GEOMETRY_MISMATCH: 屏幕尺寸或方向与录制首段不一致" }
                                val start = platform.nowMs()
                                bound.awaitGeometry(packet.value, 5000)
                                origin += platform.nowMs() - start
                            }
                        }
                        is GesturePacket.Motion -> {
                            val target = origin + GestureTransform.time(packet.value.timeMs, spec.speed)
                            val wait = target - platform.nowMs()
                            if (wait > 0) delay(wait)
                            token.check(); check(user() == owner && !closed)
                            val transformed = GestureTransform.motion(packet.value, requireNotNull(geometry), bound.geometry(), spec.fit)
                            val motion = transformed.copy(downMs = origin + GestureTransform.time(transformed.downMs, spec.speed),
                                samples = transformed.samples.map { it.copy(timeMs = origin + GestureTransform.time(it.timeMs, spec.speed)) })
                            // A lost Binder reply may have delivered this event. Retain its possible contacts.
                            if (motion.phase == 0 || motion.phase == 5 || pressed != null)
                                pressed = motion.copy(action = 2, samples = listOf(motion.samples.last()))
                            check(bound.inject(motion)) { "INJECTION_REJECTED: 系统拒绝手势事件（已接受 $accepted）" }
                            pressed = motion.activeAfter(); accepted++
                        }
                        is GesturePacket.End -> Unit
                    }
                } }
                token.check()
                mapOf("status" to "ACCEPTED", "sessionId" to "", "gestureId" to metadata.id,
                    "durationMs" to metadata.durationMs, "events" to accepted, "samples" to metadata.samples,
                    "reason" to "COMPLETED", "truncated" to metadata.truncated)
            } catch (t: Throwable) {
                if (t is GesturePreparationFailure) replay.session = t.resource as GesturePlaybackSession
                val error = sourceFailure.get()?.let { IllegalStateException("SOURCE_FAILED: 回放监听不可用", it) }
                    ?: if (physical.get()) CancellationException("PHYSICAL_TOUCH: 真实触屏已取消回放").apply { initCause(t) } else t
                primary = error
                reportFailure(error)
                throw error
            } finally {
                var cleanup: Throwable? = null
                try { pressed?.let { check(replay.session?.inject(it.cancel(maxOf(it.timeMs, platform.nowMs()))) == true) {
                    "CLEANUP_UNKNOWN: 模拟触点释放结果未知"
                } } } catch (t: Throwable) { cleanup = t }
                try { replay.release() } catch (t: Throwable) { if (cleanup == null) cleanup = t else cleanup.addSuppressed(t) }
                synchronized(lock) {
                    replay.executing = false
                    if (replay.session == null && replay.file == null) replays.remove(replay)
                    cleanup?.let { if (user() == owner) lastFailure = owner to (it.message ?: "回放清理失败").take(512) }
                }
                disposeIfIdle()
                if (cleanup != null) { if (primary != null) primary.addSuppressed(cleanup) else throw cleanup }
            }
        }
    }
    fun reset(reason: String = "USER_CHANGED") {
        val tokens = synchronized(lock) {
            lastFailure = null
            current?.let { finishLocked(it, true, reason, true) }
            replays.filter { it.executing }.map { it.token }
        }
        tokens.forEach { it.cancelled = true }
    }
    private fun disposeIfIdle() {
        val start = synchronized(lock) {
            if (!closed || current != null || replays.any { it.executing } || disposing || io.isShutdown) false
            else { disposing = true; true }
        }
        if (!start) return
        io.execute {
            try {
                val pending = synchronized(lock) { replays.toList() }
                var failure: Throwable? = null
                pending.forEach { replay ->
                    try { replay.release(); synchronized(lock) { replays.remove(replay) } }
                    catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) }
                }
                try { platform.close() } catch (t: Throwable) { if (failure == null) failure = t else failure!!.addSuppressed(t) }
                failure?.let { throw it }
                check(isIdle()) { "手势后端仍持有资源" }
                timers.shutdown(); io.shutdown(); retired.complete(Unit)
            } catch (t: Throwable) {
                synchronized(lock) { disposing = false }
                retired.completeExceptionally(t) // A later explicit close may retry; no periodic cleanup.
            }
        }
    }
    override fun close() {
        val tokens = synchronized(lock) {
            closed = true
            if (retired.isCompletedExceptionally) retired = CompletableFuture()
            current?.let { r ->
                if (r.phase == "FAILED") { r.phase = "STOPPING"; io.execute { finish(r) } }
                else finishLocked(r, true, "HOST_CLOSED", true)
            }
            replays.filter { it.executing }.map { it.token }
        }
        tokens.forEach { it.cancelled = true }
        disposeIfIdle()
    }
    fun awaitClosed(timeoutMs: Long): Boolean {
        if (!closed || workerHere.get() == true) return false
        workerHere.remove()
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0))
        fun remaining() = (until - System.nanoTime()).coerceAtLeast(0)
        try { retired.get(remaining(), TimeUnit.NANOSECONDS) }
        catch (_: TimeoutException) { return false }
        catch (_: ExecutionException) { return false }
        return io.awaitTermination(remaining(), TimeUnit.NANOSECONDS) &&
            timers.awaitTermination(remaining(), TimeUnit.NANOSECONDS) && isIdle()
    }
}
