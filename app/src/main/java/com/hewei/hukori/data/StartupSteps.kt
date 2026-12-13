package com.hewei.hukori.data

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor

internal enum class StartupState { PENDING, WAITING_UNLOCK, WAITING_EVENT, RUNNING, COMPLETE, FAILED }
internal data class StartupStatus(val state: StartupState, val failure: String? = null)

/** One connection generation. Events retry failures; dependency completion never retries a failure. */
internal class StartupSteps(
    private val executor: Executor,
    private val unlocked: () -> Boolean,
    private val current: () -> Boolean,
    private val changed: () -> Unit,
    private val steps: List<Step>,
) {
    class Step(val name: String, val credentialProtected: Boolean = false,
        val after: Set<String> = emptySet(), val run: () -> Boolean)
    private val lock = Any()
    private val status = steps.associate { it.name to StartupStatus(StartupState.PENDING) }.toMutableMap()
    private val dirty = mutableSetOf<String>()
    private var event = 0L
    private var running = 0
    private var closed = false
    private val drained = CompletableFuture<Unit>()

    init {
        require(steps.map { it.name }.distinct().size == steps.size)
        require(steps.all { step -> step.after.all { it in status && it != step.name } })
    }

    fun snapshot(): Map<String, StartupStatus> = synchronized(lock) { status.toMap() }

    fun request(invalidate: Set<String> = emptySet()) {
        synchronized(lock) {
            if (closed) return
            event++
            for (step in steps) {
                val state = status.getValue(step.name).state
                if (step.name in invalidate && state == StartupState.RUNNING) dirty += step.name
                else if (step.name in invalidate || state in setOf(StartupState.FAILED, StartupState.WAITING_EVENT))
                    status[step.name] = StartupStatus(StartupState.PENDING)
            }
        }
        advance()
    }

    private fun advance() {
        val dispatch = synchronized(lock) {
            if (closed || !current()) return
            steps.mapNotNull { step ->
                val state = status.getValue(step.name).state
                if (state != StartupState.PENDING && state != StartupState.WAITING_UNLOCK) return@mapNotNull null
                if (step.credentialProtected && !unlocked()) {
                    status[step.name] = StartupStatus(StartupState.WAITING_UNLOCK)
                    return@mapNotNull null
                }
                if (step.after.any { status.getValue(it).state != StartupState.COMPLETE }) return@mapNotNull null
                status[step.name] = StartupStatus(StartupState.RUNNING)
                running++
                step to event
            }
        }
        runCatching(changed)
        dispatch.forEach { (step, attempt) ->
            try {
                executor.execute {
                    val result = runCatching { if (current()) step.run() else false }
                    finish(step, attempt, result)
                }
            } catch (error: Exception) { finish(step, attempt, Result.failure(error)) }
        }
    }

    private fun finish(step: Step, attempt: Long, result: Result<Boolean>) {
        synchronized(lock) {
            running--
            if (!closed && current()) {
                val invalidated = dirty.remove(step.name)
                status[step.name] = when {
                    invalidated || (result.getOrNull() != true && event > attempt) -> StartupStatus(StartupState.PENDING)
                    result.isFailure -> StartupStatus(StartupState.FAILED, result.exceptionOrNull()!!.javaClass.simpleName)
                    result.getOrThrow() -> StartupStatus(StartupState.COMPLETE)
                    else -> StartupStatus(StartupState.WAITING_EVENT)
                }
            }
            if (closed && running == 0) drained.complete(Unit)
        }
        runCatching(changed)
        advance()
    }

    /** Cancellation stops admission; this future means all actual calls have returned. */
    fun close(): CompletableFuture<Unit> = synchronized(lock) {
        closed = true
        if (running == 0) drained.complete(Unit)
        drained
    }
}
