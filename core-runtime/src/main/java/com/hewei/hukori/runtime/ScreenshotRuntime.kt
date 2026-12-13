package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CancellationException

interface ScreenshotPort {
    fun capture(spec: ScreenshotSpec, token: RunToken, complete: (Result<ScreenshotResult>) -> Unit): AutoCloseable
}
object ScreenshotRuntime {
    fun register(handlers: CapabilityHandlers, host: RuntimeHost, port: ScreenshotPort) {
        handlers.registerPrepared(ScreenshotAction.PROVIDER, { node ->
            val configured = ScreenshotAction.parse(node)
            ScreenshotAction.validate(configured, deferred=true)
            PreparedScript { bindings, token ->
                token.check();host.checkScope(token.executionScope)
                val spec=ScreenshotAction.resolve(configured, RuntimeInputReferences(host, bindings))
                val future=CompletableFuture<Any?>()
                val handle=port.capture(spec,token) { reply ->
                    reply.fold({ result ->
                        try { token.check();host.checkScope(token.executionScope);future.complete(result.asMap()) }
                        catch(t: Throwable) { future.completeExceptionally(t) }
                    }, future::completeExceptionally)
                }
                PendingAction(future) { handle.close() }
            }
        }, ConditionHandler { error("截图动作不能作为条件") })
    }
}
