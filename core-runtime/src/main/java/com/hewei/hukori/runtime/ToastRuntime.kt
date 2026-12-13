package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

fun interface ToastPort { fun show(value: ToastConfiguration, token: RunToken): String }

object ToastRuntime {
    fun register(handlers: CapabilityHandlers, host: RuntimeHost, port: ToastPort) {
        handlers.registerPrepared(ToastCapability.SHOW, { node ->
            val config = ToastCapability.parse(node)
            PreparedScript { bindings, token ->
                token.check(); host.checkScope(token.executionScope)
                val message = InputReferences.render(InputReferences.resolve(config.message,RuntimeInputReferences(host,bindings)).value)
                require(message.isNotBlank()) { "吐司文本不能为空" }
                require(message.length <= 32768) { "展开后的吐司文本过长" }
                port.show(config.copy(message = message),token)
            }
        }, ConditionHandler { error("吐司不能作为条件") })
    }
}
