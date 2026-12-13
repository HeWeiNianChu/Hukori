package com.hewei.hukori.ipc

import android.annotation.SuppressLint
import android.os.Handler
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/** An owned, independent transaction. Android P already has this contract as a hidden API. */
@SuppressLint("BlockedPrivateApi", "SoonBlockedPrivateApi")
object HukoriSurfaceCommit {
    private class Contract {
        val surface = Class.forName("android.view.SurfaceControl")
        val type = Class.forName("android.view.SurfaceControl\$Transaction")
        val constructor = type.getConstructor()
        val close = type.getMethod("close").also { check(it.returnType == Void.TYPE && !Modifier.isStatic(it.modifiers)) }
        val hide = type.getMethod("hide", surface).also { check(it.returnType == type && !Modifier.isStatic(it.modifiers)) }
        val show = type.getMethod("show", surface).also { check(it.returnType == type && !Modifier.isStatic(it.modifiers)) }
        val callback = runCatching { Class.forName("android.view.SurfaceControl\$TransactionCommittedListener") }.getOrNull()
        val committed = callback?.let { c -> runCatching { type.getMethod("addTransactionCommittedListener", Executor::class.java, c) }.getOrNull() }
        val apply = if (committed != null) type.getMethod("apply")
            else type.getDeclaredMethod("apply", Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        init {
            check(apply.returnType == Void.TYPE && !Modifier.isStatic(apply.modifiers))
            if (committed != null) check(callback!!.isInterface && callback.getMethod("onTransactionCommitted").returnType == Void.TYPE)
        }
    }
    private val preparation by lazy { runCatching { Contract() } }
    // Only failed local releases remain here; caller budgets bound in-flight work, and a failure
    // stops further allocation. Explicit close of that owner can recover it; there is no retry loop.
    private val unreleased = java.util.IdentityHashMap<Any, Throwable>()
    private var released = CompletableFuture.completedFuture(Unit)
    val hasUnreleased: Boolean get() = synchronized(unreleased) { unreleased.isNotEmpty() }
    val available: Boolean get() = preparation.isSuccess
    fun create(): Any {
        synchronized(unreleased) { check(unreleased.isEmpty()) { "上一 Surface 事务关闭失败，资源仍由宿主持有" } }
        return preparation.getOrThrow().constructor.newInstance()
    }
    fun isTransaction(value: Any): Boolean = preparation.getOrThrow().type.isInstance(value)
    fun hide(transaction: Any, surface: Any) { preparation.getOrThrow().hide.invoke(transaction, surface) }
    fun show(transaction: Any, surface: Any) { preparation.getOrThrow().show.invoke(transaction, surface) }
    fun close(transaction: Any) = release(transaction, failedOnly = false)
    private fun release(transaction: Any, failedOnly: Boolean) {
        val signal = synchronized(transaction) {
            if (failedOnly && synchronized(unreleased) { !unreleased.containsKey(transaction) }) return
            try { preparation.getOrThrow().close.invoke(transaction) }
            catch (t: Throwable) {
                synchronized(unreleased) {
                    if (unreleased.isEmpty()) released = CompletableFuture()
                    unreleased[transaction] = t
                }
                throw t
            }
            synchronized(unreleased) { unreleased.remove(transaction); released.takeIf { unreleased.isEmpty() } }
        }
        // Never invoke host retirement callbacks while holding a transaction or registry lock.
        signal?.complete(Unit)
    }
    fun whenReleased(complete: () -> Unit) {
        val signal = synchronized(unreleased) { released }
        signal.thenRun(complete)
    }
    /** An explicit host cleanup may retry failed local releases; never touches in-flight owners. */
    fun retryFailedCloses() {
        val failed = synchronized(unreleased) { unreleased.keys.toList() }
        var failure: Throwable? = null
        failed.forEach { transaction ->
            try { release(transaction, failedOnly = true) }
            catch (t: Throwable) { if (failure == null) failure = t else if (failure !== t) failure!!.addSuppressed(t) }
        }
        failure?.let { throw it }
    }

    /** Completion includes both the actual commit and release of our Java transaction owner. */
    fun apply(transaction: Any, io: Executor, ui: Handler, complete: (Result<Unit>) -> Unit) {
        val contract = preparation.getOrThrow()
        val delivered = AtomicBoolean()
        val entered = AtomicBoolean()
        val releasing = AtomicBoolean()
        val gate = Any()
        var committed = false
        var exited = false
        var failure: Throwable? = null
        fun deliverIfReady() {
            val result = synchronized(gate) {
                if (!exited || (failure == null && !committed)) null
                else failure?.let { Result.failure<Unit>(it) } ?: Result.success(Unit)
            } ?: return
            if (delivered.compareAndSet(false, true) && !ui.post { complete(result) })
                android.util.Log.e("HukoriSurface", "Window Looper stopped before Surface retirement")
        }
        fun failed(t: Throwable) = synchronized(gate) {
            val actual = t.cause ?: t
            if (failure == null) failure = actual else if (failure !== actual) failure!!.addSuppressed(actual)
        }
        fun release() {
            if (!releasing.compareAndSet(false, true)) return
            try { close(transaction) } catch (t: Throwable) { failed(t) }
            synchronized(gate) { exited = true }
            deliverIfReady()
        }
        try { io.execute {
            if (!entered.compareAndSet(false, true)) return@execute
            try {
                if (contract.committed != null) {
                    val listener = Proxy.newProxyInstance(contract.callback!!.classLoader, arrayOf(contract.callback)) { proxy, method, args ->
                        when (method.name) {
                            "onTransactionCommitted" -> { synchronized(gate) { committed = true }; deliverIfReady(); null }
                            "equals" -> proxy === args?.firstOrNull()
                            "hashCode" -> System.identityHashCode(proxy)
                            "toString" -> "HukoriSurfaceCommit"
                            else -> null
                        }
                    }
                    contract.committed.invoke(transaction, Executor(Runnable::run), listener)
                    contract.apply.invoke(transaction)
                } else {
                    contract.apply.invoke(transaction, true)
                    synchronized(gate) { committed = true }
                }
            } catch (t: Throwable) { failed(t) }
            finally { release() }
        } } catch (t: Throwable) {
            if (entered.compareAndSet(false, true)) { failed(t); release() }
            else android.util.Log.e("HukoriSurface", "Executor failed after transaction ownership entered; awaiting its completion", t)
        }
    }
}
