package com.hewei.hukori.hook

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Tracks one original suspending click stage, including its resumed, null-input entry.
 *
 * A stage borrows the original continuation and context. It never cancels their Job, launches a
 * coroutine, stores a Hook Chain, or resumes an original method to probe whether it is finished.
 * The caller invokes [observe] only at a verified initial entry. At a resumed entry [token] finds
 * the same request through that method's compiler continuation and the wrapper's identity.
 * This is the lifetime primitive for the modern click route, not a complete click implementation.
 */
internal class QuickSettingsClickSuspensions(
    private val members: SystemBarMembers,
    private val retain: () -> AutoCloseable,
    private val capacity: Int = 64,
    private val changed: () -> Unit = {},
) : AutoCloseable {
    private val continuation = members.type("kotlin.coroutines.Continuation")
    private val base = members.type("kotlin.coroutines.jvm.internal.BaseContinuationImpl")
    private val completion = members.method(base.name, "getCompletion", continuation.name)
    private val context = members.method(continuation.name, "getContext", "kotlin.coroutines.CoroutineContext")
    private val resume = members.method(continuation.name, "resumeWith", "void", "java.lang.Object")
    private val throwFailure = members.method("kotlin.ResultKt", "throwOnFailure", "void", "java.lang.Object")
    private val suspended = requireNotNull(members.type("kotlin.coroutines.intrinsics.CoroutineSingletons").enumConstants)
        .single { (it as Enum<*>).name == "COROUTINE_SUSPENDED" }
    private val lock = Any()
    private val stages = HashSet<Stage>()
    private val drained = CompletableFuture<Unit>()
    private var closed = false

    init { require(capacity > 0) }

    private inner class Stage(var request: Any?, var next: Any?, var onExit: ((Throwable?) -> Unit)?) {
        var lease: AutoCloseable? = null
        var invocationReturned = false
        var resumed = false
        var resumeReturned = false
        var signalled = false
        var finishing = false
        var failed = false
        var released = false
        var failure: Throwable? = null

        fun record(error: Throwable) = synchronized(this) {
            if (failure == null) failure = error
            else if (failure !== error) failure!!.addSuppressed(error)
        }

        fun finish() {
            val notify = synchronized(this) {
                if (!invocationReturned || !signalled || resumed && !resumeReturned || finishing || failed || released) return
                finishing = true
                onExit
            }
            try {
                // The observer and its synchronous dependants are covered by the same owner.
                requireNotNull(notify).invoke(synchronized(this) { failure })
            } catch (error: Throwable) {
                record(error)
                synchronized(this) { failed = true; finishing = false }
                return // Unknown observer cleanup is not replayed by close().
            }
            try { requireNotNull(lease).close() }
            catch (error: Throwable) {
                record(error)
                synchronized(this) { failed = true; finishing = false }
                return // An arbitrary AutoCloseable need not be idempotent; retain its identity.
            }
            synchronized(this) {
                released = true; finishing = false
                request = null; next = null; onExit = null; lease = null
            }
            synchronized(lock) { stages.remove(this); completeDrain() }
            changed()
        }
    }

    private inner class Resume(private val stage: Stage, private val originalContext: Any) : java.lang.reflect.InvocationHandler {
        val tracker: QuickSettingsClickSuspensions get() = this@QuickSettingsClickSuspensions
        fun request(): Any? = synchronized(stage) { if (stage.released) null else stage.request }
        override fun invoke(proxy: Any, method: Method, args: Array<out Any?>?): Any? = when (method.name) {
            "getContext" -> originalContext
            "resumeWith" -> {
                val next = synchronized(stage) {
                    check(!stage.resumed && !stage.released) { "磁贴原续体被重复恢复" }
                    stage.resumed = true
                    requireNotNull(stage.next)
                }
                val encoded = requireNotNull(args)[0]
                try { throwFailure.call(null, encoded) } catch (error: Throwable) { stage.record(error) }
                try {
                    // Forward exactly the original encoded success/failure on its original thread.
                    resume.call(next, encoded)
                } catch (error: Throwable) {
                    stage.record(error)
                    throw error
                } finally {
                    synchronized(stage) { stage.signalled = true; stage.resumeReturned = true }
                    stage.finish()
                }
                null
            }
            "equals" -> proxy === args?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "Hukori original click continuation"
            else -> error("Unsupported original click continuation member: ${method.name}")
        }
    }

    /** No continuation/heap walk: only this exact wrapper or a compiler frame's direct completion.
     * Resumed compiler methods pass null input. Looking only at the input would lose the guard.
     * Wrappers belonging to another tracker, completed stages and unrelated frames do not match.
     */
    fun token(value: Any?): Any? {
        if (value == null) return null
        val candidate = if (base.isInstance(value)) completion.call(value) else value
        if (candidate == null || !Proxy.isProxyClass(candidate.javaClass)) return null
        val handler = Proxy.getInvocationHandler(candidate)
        if (handler !is QuickSettingsClickSuspensions.Resume) return null
        // Inner-class type is shared across tracker instances; owner identity is also necessary.
        return if (handler.tracker === this) handler.request() else null
    }

    /** [original] is invoked once, synchronously. It can close over a Hook Chain for this call only;
     * neither it nor that Chain is stored in the wrapper or in a completion callback.
     */
    fun observe(request: Any, originalContinuation: Any, onExit: (Throwable?) -> Unit,
        original: (Any) -> Any?): Any? {
        require(continuation.isInstance(originalContinuation)) { "磁贴原续体加载归属不匹配" }
        val stage = synchronized(lock) {
            if (closed) throw RejectedExecutionException("磁贴原调用观察入口已关闭")
            if (stages.size >= capacity) throw RejectedExecutionException("磁贴原调用观察已满")
            Stage(request, originalContinuation, onExit).also(stages::add)
        }
        try { stage.lease = retain() }
        catch (error: Throwable) {
            synchronized(lock) { stages.remove(stage); completeDrain() }
            throw error
        }
        try {
            val originalContext = requireNotNull(context.call(originalContinuation))
            val handler = Resume(stage, originalContext)
            val wrapped = Proxy.newProxyInstance(continuation.classLoader, arrayOf(continuation), handler)
            val answer = original(wrapped)
            if (answer !== suspended) synchronized(stage) {
                if (stage.resumed) stage.record(IllegalStateException("磁贴原调用同时返回结果并恢复续体"))
                stage.signalled = true
            }
            return answer
        } catch (error: Throwable) {
            stage.record(error)
            synchronized(stage) { stage.signalled = true }
            throw error
        } finally {
            synchronized(stage) { stage.invocationReturned = true }
            stage.finish()
        }
    }

    val idle: Boolean get() = synchronized(lock) { stages.isEmpty() }
    fun failures(): List<Throwable> = synchronized(lock) { stages.toList() }
        .mapNotNull { synchronized(it) { it.failure.takeIf { _ -> it.failed } } }
    private fun completeDrain() {
        if (closed && stages.isEmpty()) drained.complete(Unit)
    }
    override fun close() = synchronized(lock) {
        closed = true
        // Stopping observation admission never cancels a borrowed continuation or Job.
        completeDrain()
    }
    fun awaitClosed(timeoutMs: Long): Boolean = try {
        drained.get(timeoutMs, TimeUnit.MILLISECONDS); true
    } catch (_: TimeoutException) { false }
}

private fun Method.call(receiver: Any?, vararg args: Any?): Any? = try { invoke(receiver, *args) }
catch (error: InvocationTargetException) { throw error.targetException }
