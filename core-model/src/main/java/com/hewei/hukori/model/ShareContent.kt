package com.hewei.hukori.model

import kotlinx.serialization.json.*

object ShareContent {
    const val ID = "system.content.share"
    const val MAX_ATTACHMENTS = 16
    val definition = CapabilityDefinition(
        id = "builtin.$ID", name = "分享内容", category = "内容", icon = "material:Share",
        description = "通过系统分享面板分享文本和附件。附件支持可读取的绝对路径或 content URI，每行一项；提交不代表接收应用已完成处理。",
        parameters = listOf(
            ParameterField("text", "文本", defaultValue = JsonPrimitive(""), multiline = true),
            ParameterField("attachments", "附件路径 / URI", defaultValue = JsonPrimitive(""), multiline = true),
            ParameterField("mimeType", "MIME 类型 / 留空自动识别", defaultValue = JsonPrimitive("")),
            ParameterField("title", "分享面板标题", defaultValue = JsonPrimitive(""))),
        script = ScriptNode(provider = ID), outputs = "result：Map，status=SUBMITTED、attachmentCount", createdAt = 0)
    fun attachments(value: String) = value.lineSequence().map(String::trim).filter(String::isNotEmpty).toList().also { items ->
        require(items.size <= MAX_ATTACHMENTS) { "一次最多分享 $MAX_ATTACHMENTS 个附件" }
        require(items.all { it.length <= 8192 && (it.startsWith("/") || it.startsWith("content://") || it.startsWith("file://")) }) { "附件需要绝对路径或 content/file URI" }
    }
    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false): SystemControlPlan {
        val raw = definition.parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
        val values = definition.parameters.associate { field ->
            val value = raw.getValue(field.key)
            require(value is JsonPrimitive && value != JsonNull) { "${field.label}需要文本" }
            require(value.content.length <= 262144) { "${field.label}超出长度上限" }
            field.key to value.content
        }
        fun dynamic(key: String) = deferred && InputReferences.mayDeferValidation(values.getValue(key))
        if (!dynamic("attachments")) attachments(values.getValue("attachments"))
        val mime = values.getValue("mimeType")
        if (!dynamic("mimeType")) require(mime.isEmpty() || mime.matches(Regex("[A-Za-z0-9!#$&^_.+*-]+/[A-Za-z0-9!#$&^_.+*-]+"))) { "MIME 类型无效" }
        if (!template) require(values.getValue("text").isNotEmpty() || values.getValue("attachments").isNotBlank()) { "请输入文本或附件" }
        require(values.getValue("title").length <= 1024) { "分享标题过长" }
        return SystemControlPlan(ID, node.id, values)
    }
}
