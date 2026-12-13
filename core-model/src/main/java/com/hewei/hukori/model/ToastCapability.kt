package com.hewei.hukori.model

import kotlinx.serialization.json.*

data class ToastConfiguration(val source: String, val message: String, val duration: String)
object ToastCapability {
    const val SHOW = "ui.toast.show"
    const val MIN_RUNTIME_VERSION = 18
    val sources = linkedMapOf("SYSTEM" to "系统吐司", "APP" to "软件吐司（应弦）")
    val durations = linkedMapOf("SHORT" to "短吐司", "LONG" to "长吐司")
    val definition = CapabilityDefinition(id = "builtin.action.toast", name = "显示吐司", description = "由系统或应弦应用显示短吐司、长吐司",
        category = "提示", keywords = listOf("Toast", "吐司", "吐丝", "提示", "系统吐司", "软件吐司"), icon = "material:Chat",
        parameters = listOf(ParameterField("source", "来源", ParameterType.CHOICE, defaultValue = JsonPrimitive("SYSTEM"), choices = sources.keys.toList()),
            ParameterField("message", "文本", defaultValue = JsonPrimitive("")),
            ParameterField("duration", "时长", ParameterType.CHOICE, defaultValue = JsonPrimitive("SHORT"), choices = durations.keys.toList())),
        script = ScriptNode(provider = SHOW), createdAt = 0)
    fun parse(node: ScriptNode): ToastConfiguration {
        require(node.provider == SHOW)
        val c = node.configuration + node.boundParameters
        require(c.keys.all { it in setOf("source", "message", "duration") }) { "未知吐司参数" }
        require(c.values.all { it is JsonPrimitive && it.isString }) { "吐司参数需要文本" }
        fun text(key: String, default: String) = (c[key] as? JsonPrimitive)?.content ?: default
        val source = text("source", "SYSTEM"); val duration = text("duration", "SHORT"); val message = text("message", "")
        require(source in sources && duration in durations) { "吐司来源或时长无效" }
        require(message.length <= 32768) { "吐司文本过长" }
        return ToastConfiguration(source, message, duration)
    }
}
