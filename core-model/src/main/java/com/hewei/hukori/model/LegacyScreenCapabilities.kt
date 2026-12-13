package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive

/** Decode old rules without dropping their data or guessing which displays an old name meant.
 * These definitions are deliberately absent from the component catalog and cannot execute. */
object LegacyScreenCapabilities {
    private const val REGISTER = "system.screen.instance.register"
    private const val MANAGE = "system.screen.instance.manage"
    private const val MATCH = "system.screen.instance.match"
    const val MESSAGE = "此节点使用旧版命名实例，请替换为「息屏运行」动作或「息屏运行状态」条件并选择显示范围；原配置已保留"
    val actions = setOf(REGISTER, MANAGE)
    val conditions = setOf(MATCH)
    val providers = actions + conditions
    val definitions: List<CapabilityDefinition> by lazy {
        fun text(key: String, label: String, default: String) = ParameterField(key, label, defaultValue = JsonPrimitive(default))
        fun choice(key: String, label: String, values: List<String>, default: String) = ParameterField(key, label, ParameterType.CHOICE, defaultValue = JsonPrimitive(default), choices = values)
        val id = text("instanceId", "旧版标识", "听剧")
        listOf(
            REGISTER to listOf(id, choice("scope", "显示范围", DisplayScope.entries.map { it.name }, "MAIN"), text("displayIds", "屏幕标识", ""), ParameterField("keepAwake", "旧版选项", ParameterType.BOOLEAN, defaultValue = JsonPrimitive(true))),
            MANAGE to listOf(id, choice("operation", "旧版操作", listOf("ENABLE", "PAUSE", "REMOVE", "PAUSE_ALL"), "PAUSE")),
            MATCH to listOf(id, choice("state", "旧版状态", listOf("REGISTERED", "PAUSED", "ACTIVE", "ERROR"), "ACTIVE"))
        ).map { (provider, fields) -> CapabilityDefinition(id = "builtin.$provider", kind = if(provider == MATCH) CapabilityKind.CONDITION else CapabilityKind.ACTION,
            name = if(provider == MATCH) "息屏运行状态（旧版节点）" else "息屏运行（旧版节点）", description = MESSAGE, category = "屏幕",
            parameters = fields, script = ScriptNode(source = "", provider = provider), createdAt = 0) }
    }
}
