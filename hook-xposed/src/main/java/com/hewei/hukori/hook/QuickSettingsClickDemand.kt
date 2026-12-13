package com.hewei.hukori.hook

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

/** Borrows the ONE existing shared state flow to activate its original upstream. It never
 * collects the cold userInputFlow itself. Owned subscriptions survive through actual input exit.
 */
internal class QuickSettingsClickDemand(private val calls: QuickSettingsForeignCalls, private val dispatcher: Any,
    state: Any, subscriptions: Any) : AutoCloseable {
    private val readyState = CompletableFuture<Unit>()
    private val readyInput = CompletableFuture<Unit>()
    private val owned = ArrayList<QuickSettingsForeignCalls.Call>(2)
    init {
        try {
            val stateCall = calls.collect(dispatcher, state) { value -> if (value != null) readyState.complete(Unit) }
            owned += stateCall
            stateCall.result.whenComplete { _, failure ->
                val error = failure ?: IllegalStateException("磁贴原状态订阅已结束")
                readyState.completeExceptionally(error); readyInput.completeExceptionally(error)
            }
            val countCall = calls.collect(dispatcher, subscriptions) { value ->
                require(value is Int && value >= 0) { "磁贴原输入订阅数契约不匹配" }
                if (value > 0) readyInput.complete(Unit)
            }
            owned += countCall
            countCall.result.whenComplete { _, failure ->
                val error = failure ?: IllegalStateException("磁贴原输入订阅观察已结束")
                readyInput.completeExceptionally(error); readyState.completeExceptionally(error)
            }
        } catch (failure: Throwable) { close(); throw failure }
    }
    fun await() {
        try { CompletableFuture.allOf(readyState, readyInput).get(5, TimeUnit.SECONDS) }
        catch (failure: ExecutionException) { throw (failure.cause ?: failure) }
        catch (failure: InterruptedException) { Thread.currentThread().interrupt(); throw failure }
    }
    override fun close() {
        var failure: Throwable? = null
        owned.forEach { call -> try { call.cancel() } catch (error: Throwable) {
            if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
        } }
        failure?.let { throw it }
    }
}
