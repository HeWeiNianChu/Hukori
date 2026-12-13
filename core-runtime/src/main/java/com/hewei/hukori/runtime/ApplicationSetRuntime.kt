package com.hewei.hukori.runtime

import com.hewei.hukori.model.ApplicationSetCapabilities
import com.hewei.hukori.model.ScriptNode
import com.hewei.hukori.model.Wire

object ApplicationSetRuntime {
    fun register(handlers:CapabilityHandlers,host:RuntimeHost) {
        (ApplicationSetCapabilities.actions+ApplicationSetCapabilities.conditions).forEach { provider ->
            handlers.registerPrepared(provider,{ node -> prepare(node,host) },ConditionHandler {
                it as? Boolean ?: error("应用集条件必须返回 Boolean")
            })
        }
    }

    private fun prepare(node:ScriptNode,host:RuntimeHost):PreparedScript = PreparedScript { bindings,token ->
        fun checkActive() { token.check();if(token.executionScope>=0)host.checkScope(token.executionScope) }
        checkActive()
        val data=host.data ?: throw CapabilityUnavailable("当前运行环境不支持应用集")
        val values=ApplicationSetCapabilities.resolve(node,RuntimeInputReferences(host,bindings,token.commandOwner))
        val result:Any?=when(node.provider) {
            ApplicationSetCapabilities.CREATE -> {
                val packages=ApplicationSetCapabilities.packages(values.getValue("packageNames"),allowEmpty=true)
                val id=java.util.UUID.randomUUID().toString()
                data.mutateApplicationMembers { settings, owner -> checkActive();ApplicationSetCapabilities.create(settings,values.getValue("name"),packages,id,values.getValue("description"), owner) }
                mapOf("result" to true,"applicationSetId" to id)
            }
            ApplicationSetCapabilities.RENAME -> {
                data.mutateApplicationSets { checkActive();ApplicationSetCapabilities.rename(it,values.getValue("setId"),values.getValue("name")) }
                mapOf("result" to true)
            }
            ApplicationSetCapabilities.ADD -> {
                val packages=ApplicationSetCapabilities.packages(values.getValue("packageNames"))
                data.mutateApplicationMembers { settings, owner -> checkActive();ApplicationSetCapabilities.add(settings,values.getValue("setId"),packages, owner) }
                mapOf("result" to true)
            }
            ApplicationSetCapabilities.REMOVE -> {
                val packages=ApplicationSetCapabilities.packages(values.getValue("packageNames"))
                data.mutateApplicationMembers { settings, owner -> checkActive();ApplicationSetCapabilities.remove(settings,values.getValue("setId"),packages.toSet(), owner) }
                mapOf("result" to true)
            }
            ApplicationSetCapabilities.DELETE -> {
                data.mutateApplicationSets { checkActive();ApplicationSetCapabilities.delete(it,values.getValue("setId")) }
                mapOf("result" to true)
            }
            ApplicationSetCapabilities.EXISTS -> data.applicationSetExists(values.getValue("setId"),::checkActive)
            ApplicationSetCapabilities.CONTAINS -> data.applicationSetContains(values.getValue("setId"),values.getValue("packageName"),::checkActive)
            ApplicationSetCapabilities.INSTALLED -> data.applicationInstalled(values.getValue("packageName"),::checkActive)
            else -> error("未知应用集能力：${node.provider}")
        }
        checkActive()
        result
    }
}
