package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.CompletableFuture

fun interface DialogPort {
    /** Callback may be synchronous. Closing the handle must terminate only this request. */
    fun show(spec: DialogSpec, token: RunToken, complete: (Result<DialogReply>) -> Unit): AutoCloseable
}
object DialogRuntime {
    fun register(handlers: CapabilityHandlers, host: RuntimeHost, port: DialogPort) {
        DialogCapabilities.providers.forEach { provider -> handlers.registerPrepared(provider, { node ->
            val configured=DialogCapabilities.parse(node);DialogCapabilities.validate(configured,node.outputKey)
            PreparedScript { bindings,token ->
                token.check();host.checkScope(token.executionScope)
                val spec=DialogCapabilities.resolve(configured,RuntimeInputReferences(host,bindings))
                DialogCapabilities.validate(spec,node.outputKey)
                val result=CompletableFuture<Any?>()
                val handle=port.show(spec,token) { reply ->
                    reply.fold({ response ->
                        try { token.check();host.checkScope(token.executionScope);result.complete(DialogCapabilities.result(spec,response)) }
                        catch(t:Throwable) { result.completeExceptionally(t) }
                    }, result::completeExceptionally)
                }
                PendingAction(result) { handle.close() }
            }
        }, ConditionHandler { error("对话框不能作为条件") }) }
    }
}
