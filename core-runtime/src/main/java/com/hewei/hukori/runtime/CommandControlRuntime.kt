package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

internal object CommandControlRuntime {
    fun register(handlers:CapabilityHandlers,host:RuntimeHost,cancel:(String?)->Int) {
        CommandControls.providers.forEach { id -> handlers.registerPrepared(id,{ node ->
            val plan=CommandControls.parse(node,deferred=true)
            PreparedScript { bindings,token ->
                token.check();host.checkScope(token.executionScope)
                val ruleId=if(id==CommandControls.STOP_ALL)null else InputReferences.render(InputReferences.resolve(plan.text("ruleId"),RuntimeInputReferences(host,bindings)).value)
                when(id) {
                    CommandControls.ENABLED -> {
                        val target=requireNotNull(ruleId)
                        val enabled=host.data?.setEnabledOperation(target,plan.text("operation")) ?: run {
                            var result=false
                            host.update { snapshot ->
                                val rule=snapshot.rules.singleOrNull { it.id==target } ?: error("指令不存在")
                                require(!rule.isCommand){"请选择自动指令"}
                                result=when(plan.text("operation")){"ENABLE"->true;"DISABLE"->false;else->!rule.enabled}
                                snapshot.copy(rules=snapshot.rules.map { if(it.id==target)it.copy(enabled=result)else it })
                            }
                            result
                        }
                        mapOf("ruleId" to target,"enabled" to enabled,"status" to "SAVED")
                    }
                    else -> mapOf("requested" to cancel(ruleId),"status" to "CANCEL_REQUESTED")
                }
            }
        },ConditionHandler { error("指令控制动作不能作为条件") }) }
    }
}
