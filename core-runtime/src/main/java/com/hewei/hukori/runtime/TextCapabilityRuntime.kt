package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Pure processing stays local; Android's backtracking regex runs outside the Hook host. */
internal object TextCapabilityRuntime {
    fun register(handlers:CapabilityHandlers,host:RuntimeHost,worker:TextWorkerClient?) {
        TextCapabilities.providers.forEach { provider -> handlers.registerPrepared(provider,{ node ->
            val parsed=TextCapabilities.parse(node,deferred=true)
            val hostOnly=host.context !is android.content.Context
            val fixedPattern=hostOnly && !TextCapabilities.mayReference("pattern",parsed.text("pattern"))
            val prepared=if(fixedPattern) TextCapabilities.compile(parsed) else null
            PreparedScript { bindings,token ->
                token.check();host.checkScope(token.executionScope)
                val plan=TextCapabilities.resolve(node,RuntimeInputReferences(host,bindings))
                if(provider==TextCapabilities.PROCESS || host.context !is android.content.Context)
                    TextCapabilities.execute(prepared?.let { TextCapabilities.withInput(it,plan) } ?: TextCapabilities.compile(plan),token::check)
                else requireNotNull(worker).execute(token.executionScope.toInt(),plan,token)
            }
        },ConditionHandler { it as? Boolean ?: error("正则条件必须返回 Boolean") }) }
    }
}
