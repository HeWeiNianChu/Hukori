package com.hewei.hukori.screentools.worker

import java.util.concurrent.CancellationException

/** Explicit owners retained on close failure. Call only after work has physically returned. */
internal class HukoriToolResources : AutoCloseable {
    private val owned = ArrayList<AutoCloseable>()
    fun <T : AutoCloseable> own(value: T): T { owned.add(value); return value }
    override fun close() {
        var failure: Throwable? = null
        for (index in owned.indices.reversed()) {
            try { owned[index].close(); owned.removeAt(index) }
            catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
    val remaining get() = owned.size
}

internal class HukoriToolCancellation(private val failure: (Throwable) -> Unit) {
    @Volatile var isCancelled = false
        private set
    private var nativeCancel: (() -> Unit)? = null
    fun ensureActive() { if (isCancelled) throw CancellationException("屏幕工具请求已取消") }
    /** Hooks only request termination. They must not destroy data used by inference. */
    fun attach(hook: () -> Unit) {
        val cancelNow = synchronized(this) { check(nativeCancel == null); nativeCancel = hook; isCancelled }
        if (cancelNow) invoke(hook)
    }
    fun detach() { synchronized(this) { nativeCancel = null } }
    fun cancel(marked: () -> Unit = {}) {
        val hook = synchronized(this) { val first = !isCancelled; isCancelled = true; if (first) nativeCancel else null }
        marked()
        hook?.let(::invoke)
    }
    private fun invoke(hook: () -> Unit) { try { hook() } catch (error: Throwable) { failure(error) } }
}

internal data class HukoriToolOutcome<T>(val state: State, val value: T? = null, val error: Throwable? = null, val started: Boolean = false) {
    enum class State { OK, ERROR, CANCELLED }
}

/** Logical completion and actual resource retirement are deliberately separate notifications. */
internal class HukoriToolJob<T>(
    work: (HukoriToolCancellation, HukoriToolResources) -> T,
    val resources: HukoriToolResources,
    private val complete: (HukoriToolOutcome<T>) -> Unit,
    private val retired: () -> Unit,
    private val report: (Throwable) -> Unit,
) {
    private val lock = Any()
    private var work: ((HukoriToolCancellation, HukoriToolResources) -> T)? = work
    private var started = false
    private var exited = false
    private var terminalSent = false
    private var cleaning = false
    private var didRetire = false
    @Volatile var releaseFailure: Throwable? = null
        private set
    val cancellation = HukoriToolCancellation(::record)
    val isRetired get() = synchronized(lock) { didRetire }

    fun run() {
        val task = synchronized(lock) {
            if (started || exited) return
            started = true
            requireNotNull(work)
        }
        try {
            cancellation.ensureActive()
            val value = task(cancellation, resources)
            // The operation may already have committed an effect; never replay it on cancellation.
            emit(HukoriToolOutcome(HukoriToolOutcome.State.OK, value, started = true))
        } catch (error: Throwable) {
            if (error !is CancellationException) record(error)
            emit(HukoriToolOutcome(if (error is CancellationException) HukoriToolOutcome.State.CANCELLED else HukoriToolOutcome.State.ERROR,
                error = error, started = true))
        } finally {
            cancellation.detach()
            synchronized(lock) { work = null; exited = true }
            release()
        }
    }
    /** Executed by the queue's exactly-once rejection/removal callback. */
    fun notStarted(error: Throwable) {
        val allowed = synchronized(lock) {
            if (started || exited) false else { exited = true; work = null; true }
        }
        if (!allowed) return
        emit(HukoriToolOutcome(if (cancellation.isCancelled) HukoriToolOutcome.State.CANCELLED else HukoriToolOutcome.State.ERROR, error = error))
        release()
    }
    fun cancel() {
        cancellation.cancel {
            emit(HukoriToolOutcome(HukoriToolOutcome.State.CANCELLED, started = synchronized(lock) { started }))
        }
        release() // No-op while native/work is in flight. A later explicit cancel can retry close.
    }
    private fun emit(value: HukoriToolOutcome<T>) {
        synchronized(lock) { if (terminalSent) return; terminalSent = true }
        try { complete(value) } catch (error: Throwable) { record(error) }
    }
    private fun release() {
        synchronized(lock) { if (!exited || cleaning || didRetire) return; cleaning = true }
        var success = false
        try { resources.close(); success = true; releaseFailure = null }
        catch (error: Throwable) { releaseFailure = error; record(error) }
        finally { synchronized(lock) { cleaning = false; if (success) didRetire = true } }
        if (success) try { retired() } catch (error: Throwable) { record(error) }
    }
    private fun record(error: Throwable) { try { report(error) } catch (_: Throwable) { } }
}
