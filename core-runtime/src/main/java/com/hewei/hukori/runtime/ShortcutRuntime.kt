package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

fun interface ShortcutPort { fun launch(target:ShortcutTarget,token:RunToken):Boolean }
object ShortcutRuntime {
    fun register(handlers:CapabilityHandlers,host:RuntimeHost,port:ShortcutPort) {
        ShortcutCapabilities.providers.forEach { provider -> handlers.registerPrepared(provider,{node->
            ShortcutCapabilities.validate(node)
            val target=ShortcutCapabilities.parse(node)
            PreparedScript { _,token ->
                token.check();host.checkScope(token.executionScope)
                check(port.launch(target,token)){"系统未接受快捷方式启动请求；未尝试其他路径"}
                mapOf("shortcutId" to target.id,"packageName" to target.packageName,"status" to "SUBMITTED")
            }
        },ConditionHandler { error("快捷方式是动作，不是条件") }) }
    }
}
