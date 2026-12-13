package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.CompletableFuture

/** Session cancellation is independent of normal execution-resource disposal after SHOWN. */
interface ScreenToolPort {
    fun open(kind: ScreenToolKind, spec: ScreenToolSpec, lifetime: RunToken,
             complete: (Result<Map<String, Any?>>) -> Unit, retired: () -> Unit): AutoCloseable
}

object ScreenToolRuntime {
    fun register(handlers: CapabilityHandlers, host: RuntimeHost, port: ScreenToolPort) {
        ScreenToolActions.providers.forEach { provider ->
            handlers.registerPrepared(provider, { node ->
                val configured = ScreenToolActions.parse(node).also { ScreenToolActions.validate(it, deferred = true) }
                PreparedScript { bindings, parent ->
                    parent.check(); host.checkScope(parent.executionScope)
                    val spec = ScreenToolActions.resolve(configured,RuntimeInputReferences(host,bindings))
                    val token = RunToken().apply { executionScope = parent.executionScope }
                    val owner = ScreenToolOwner()
                    val future = CompletableFuture<Any?>()
                    val cancelled = parent.onCancellation { token.cancelled = true; owner.close() }
                    try {
                        owner.attach(port.open(ScreenToolActions.kind(provider),spec,token,{ result ->
                            result.fold({ value ->
                                try { parent.check(); host.checkScope(parent.executionScope); future.complete(value) }
                                catch (error: Throwable) { future.completeExceptionally(error); token.cancelled = true; owner.close() }
                            }, future::completeExceptionally)
                        }, { cancelled.close(); owner.retired() }))
                        if (token.cancelled) owner.close()
                    } catch (error: Throwable) { token.cancelled = true; cancelled.close(); future.completeExceptionally(error) }
                    PendingAction(future) { token.cancelled = true; owner.close() }
                }
            }, ConditionHandler { error("屏幕工具不能作为条件") })
        }
    }
}

/** Synchronous callbacks, cancellation during open, and a returned already-retired handle. */
internal class ScreenToolOwner : AutoCloseable {
    private var handle: AutoCloseable? = null
    private var closing = false
    private var retired = false
    fun attach(value: AutoCloseable) {
        val cancel = synchronized(this) {
            check(handle == null)
            if (retired) return
            handle = value
            closing
        }
        if (cancel) value.close()
    }
    fun retired() { synchronized(this) { retired = true; handle = null } }
    override fun close() {
        val value = synchronized(this) { closing = true; handle }
        value?.close()
    }
}
