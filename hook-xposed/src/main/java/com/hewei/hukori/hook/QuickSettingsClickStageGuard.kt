package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import io.github.libxposed.api.XposedInterface

/** Dispatches only registered action identities through the original pipeline.
 * Callbacks are bounded bookkeeping, never platform calls or Hook installation/cleanup.
 * The request coordinator owns terminal decisions, borrowed Job observers and hook retirement.
 */
internal class QuickSettingsClickStageGuard(
    private val contracts: QuickSettingsClickContracts,
    private val suspensions: QuickSettingsClickSuspensions,
    private val find: (Any) -> Request?,
    private val source: QuickSettingsClickSource? = null,
) {
    interface Request {
        val model: Any
        val user: Int
        val inputFlow: Any
        /** Rechecks the pinned model/user and cancellation; no I/O, blocking or new lookup. */
        fun check()
        fun arrived(kind: QuickSettingsClickContracts.Kind) {}
        fun beforeSendAborted() {}
        fun received(continuation: Any) {}
        fun admit(kind: QuickSettingsClickContracts.Kind): Boolean = true
        fun notInvoked(kind: QuickSettingsClickContracts.Kind, failure: Throwable) = failed(failure)
        fun failed(failure: Throwable)
        /** Called before original input, and once after the actual suspend stage has left. */
        fun entered(kind: QuickSettingsClickContracts.Kind)
        fun exited(kind: QuickSettingsClickContracts.Kind, failure: Throwable?)
        /** These callbacks execute under the original shared-flow monitor; record facts only. */
        fun noConsumer()
        /** Capture the original producer and original child jobs; never cancel any of them. */
        fun producer(value: Any)
        fun queued(kind: QuickSettingsClickContracts.Kind, job: Any)
        fun submitted()
    }
    private class Observation(val request: Request, val kind: QuickSettingsClickContracts.Kind)

    fun intercept(stage: QuickSettingsClickContracts.Stage, chain: XposedInterface.Chain): Any? {
        val kind = stage.kind
        val receiver = chain.thisObject
        val arguments = chain.args
        if (kind == QuickSettingsClickContracts.Kind.TAKE && source != null)
            return source.take(requireNotNull(receiver), requireNotNull(arguments[0]), find) { chain.proceed() }
        if (kind == QuickSettingsClickContracts.Kind.FREE && source != null)
            return source.free(requireNotNull(receiver), requireNotNull(arguments[0])) { chain.proceed() }
        // An initial downstream call carries its UPSTREAM stage's continuation. Only a
        // token for this same stage is a resumption; otherwise identify the actual input.
        val restored = (if (kind in resumable) suspensions.token(arguments.getOrNull(1)) as? Observation else null)
            ?.takeIf { it.kind == kind }
        val initialAction = if (restored == null) contracts.action(stage, receiver, arguments.firstOrNull()) else null
        val request = restored?.request ?: initialAction?.let(find)
            ?: return chain.proceed()
        if (kind == QuickSettingsClickContracts.Kind.EMIT_LOCKED) {
            // A zero-consumer unbuffered input is discarded by the original implementation.
            // Do not publish a Future or run cleanup while its monitor is held.
            val dropped = receiver === request.inputFlow && Thread.holdsLock(receiver) &&
                contracts.collectors.getInt(receiver) == 0 && contracts.replay.getInt(receiver) == 0 &&
                contracts.buffer.getInt(receiver) == 0
            val result = chain.proceed()
            if (dropped && result == true) request.noConsumer()
            return result
        }
        fun check() {
            request.check()
            if (stage.owner != null && stage.owner.get(receiver) !== request.model)
                throw CapabilityUnavailable("磁贴点击管线已更换数据模型")
            if (stage.user != null && contracts.userId.invoke(stage.user.get(receiver)) != request.user)
                throw CapabilityUnavailable("磁贴点击管线仍属于其他用户")
            if (contracts.currentUser.invoke(request.model) != request.user)
                throw CapabilityUnavailable("磁贴点击用户已变化")
            if (kind == QuickSettingsClickContracts.Kind.HANDLER &&
                contracts.inputUser(requireNotNull(arguments.firstOrNull())) != request.user)
                throw CapabilityUnavailable("磁贴点击处理器输入属于其他用户")
        }
        request.arrived(kind)
        if (restored == null && kind == QuickSettingsClickContracts.Kind.FALSE_FILTER) try {
            request.received(requireNotNull(arguments[1]))
        } catch (failure: Throwable) { request.failed(failure); return contracts.unit }
        if (restored == null && kind != QuickSettingsClickContracts.Kind.DELAY_RESUME && !request.admit(kind))
            return contracts.unit
        try { check() } catch (failure: Throwable) {
            if (restored != null && kind == QuickSettingsClickContracts.Kind.THROTTLE &&
                contracts.throttleFrame.isInstance(arguments[1]) && contracts.throttleLabel.getInt(arguments[1]) and Int.MAX_VALUE == 1)
                request.beforeSendAborted()
            request.failed(failure)
            // Consume just this owned input. Throwing into a borrowed collector would cancel
            // unrelated native input and could also trigger framework protective fall-through.
            return contracts.unit
        }
        if (kind == QuickSettingsClickContracts.Kind.DELAY_RESUME) {
            val before = contracts.queuedJob(stage.sendJob, receiver)
            val answer = chain.proceed()
            val after = contracts.queuedJob(stage.sendJob, receiver)
            if (after != null && after !== before) try { request.queued(QuickSettingsClickContracts.Kind.SEND, after) }
            catch (failure: Throwable) { request.failed(failure) }
            return answer
        }
        var invoked = false
        fun proceed(next: Any): Any? {
            stage.producer?.get(receiver)?.let(request::producer)
            val delayBefore = contracts.queuedJob(stage.delayJob, receiver)
            val args = arguments.toTypedArray(); args[1] = next
            invoked = true
            val answer = chain.proceed(args)
            val delayAfter = contracts.queuedJob(stage.delayJob, receiver)
            if (delayAfter != null && delayAfter !== delayBefore)
                try { request.queued(QuickSettingsClickContracts.Kind.DELAY, delayAfter) }
                catch (failure: Throwable) { request.failed(failure) }
            // The original handler has now either returned or accepted a suspension.
            // This records submission, never hardware/business completion.
            if (kind == QuickSettingsClickContracts.Kind.HANDLER) request.submitted()
            return answer
        }
        if (restored != null) return try { proceed(requireNotNull(arguments[1])) } catch (failure: Throwable) {
            if (invoked) throw failure
            request.failed(failure)
            contracts.unit
        }
        request.entered(kind)
        val exitReported = java.util.concurrent.atomic.AtomicBoolean()
        fun exited(failure: Throwable?) {
            if (exitReported.compareAndSet(false, true)) request.exited(kind, failure)
        }
        return try {
            suspensions.observe(Observation(request, kind), requireNotNull(arguments[1]),
                { failure -> exited(failure) }) { next ->
                proceed(next)
            }
        } catch (failure: Throwable) {
            if (!invoked) {
                // Capacity/retain failure occurred before an original side effect. Do not let
                // that local refusal cancel the borrowed original coroutine.
                request.notInvoked(kind, failure)
                exited(failure)
                contracts.unit
            } else throw failure
        }
    }
    private companion object {
        val resumable = setOf(QuickSettingsClickContracts.Kind.FALSE_FILTER, QuickSettingsClickContracts.Kind.POLICY,
            QuickSettingsClickContracts.Kind.THROTTLE, QuickSettingsClickContracts.Kind.MAP)
    }
}
