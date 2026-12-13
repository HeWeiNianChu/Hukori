package com.hewei.hukori.store

import com.hewei.hukori.model.*
import com.hewei.hukori.store.proto.StoreProto as P

/** Referenced entries and their local credentials are checked inside the rule transaction. */
internal object ContextMenuCatalog {
    fun validate(w:KeyValueStore.Writer,m:P.Mutation,decrypt:(P.Entry)->P.Entry,resolve:(CapabilityRef)->CapabilityDefinition) {
        fun entry(domain:String,key:String):String? {
            m.putsList.lastOrNull { it.domain==domain && it.key==key }?.let { return it.value.toStringUtf8() }
            if(m.removesList.any { it.domain==domain && it.key==key })return null
            return w.get("e/${SearchIndex.hex(domain)}/${SearchIndex.hex(key)}")?.let { decrypt(P.Entry.parseFrom(it)).value.toStringUtf8() }
        }
        val changed=m.putsList.any { it.domain=="settings" && it.key=="context-menus" || it.domain=="external-menu-tokens" } || m.removesList.any { it.domain=="settings" && it.key=="context-menus" || it.domain=="external-menu-tokens" }
        val rules=m.upsertsList.map { CapabilityRules.resolveForRuntime(RuleCodec.decode(it),resolve) }
        if(!changed && rules.none { r -> ControlCapabilities.allEvents(r).any { it.spec.provider==ExternalTriggers.MENU } })return
        val settings=entry("settings","context-menus")?.let { Wire.json.decodeFromString<ContextMenuSettings>(it) } ?: ContextMenuSettings()
        settings.validate()
        val ids=settings.entries.map { it.id }.toSet()
        settings.entries.forEach { require(entry("external-menu-tokens",it.id)?.length in 1..256) { "菜单调用密钥缺失" } }
        fun check(rule:RuleDefinition) { ControlCapabilities.allEvents(rule).filter { it.spec.provider==ExternalTriggers.MENU }.forEach {
            require(ExternalTriggers.text(it.spec,"menuId") in ids) { "菜单项目不存在或仍被指令引用" }
        } }
        rules.forEach(::check)
        if(changed) {
            val replaced=rules.map { it.id }.toSet()+m.deletesList
            var after=""
            do {
                val page=w.scan("b/",after,100)
                page.forEach { (_,bytes) -> val rule=RuleCodec.decode(P.Rule.parseFrom(bytes));if(rule.id !in replaced)check(CapabilityRules.resolveForRuntime(rule,resolve)) }
                after=page.lastOrNull()?.first.orEmpty()
            } while(page.size==100)
        }
    }
}
