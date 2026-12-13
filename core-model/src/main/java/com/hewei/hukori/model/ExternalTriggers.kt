package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID

/** System-delivered occurrences. Referrer metadata is never a caller authentication token. */
object ExternalTriggers {
    const val MIN_RUNTIME_VERSION = 46
    const val SHARE = "external.share"
    const val CALL = "external.call"
    const val MENU = "external.context_menu"
    const val BROWSER = "external.browser_link"
    const val MAX_TEXT = 65_536
    const val MAX_ATTACHMENTS = 16
    const val MAX_ATTACHMENT_BYTES = 64L * 1024 * 1024
    const val MAX_EVENT_BYTES = 256 * 1024
    val ids = setOf(SHARE, CALL, MENU, BROWSER)
    private val names = mapOf(SHARE to "接收分享", CALL to "外部调用", MENU to "上下文菜单", BROWSER to "浏览器链接拦截")
    fun title(provider: String) = names[provider].orEmpty()
    val definitions by lazy { ids.map { id -> CapabilityDefinition(
        id = "builtin.trigger.${id}", kind = CapabilityKind.TRIGGER, name = title(id),
        description = when (id) {
            SHARE -> "接收系统分享的文本、链接和附件"
            CALL -> "通过带标识和参数的链接调用自动指令"
            MENU -> "点击标准文本选择菜单中的自定义项目时触发"
            else -> "接收系统交给应弦打开的 HTTP / HTTPS 链接"
        }, category = "分享与外部调用", icon = "material:${when(id) { SHARE -> "Share"; CALL -> "Link"; MENU -> "Menu"; else -> "Language" }}",
        trigger = TriggerSpec(provider = id), script = null, createdAt = 0)
    } }
    fun text(spec: TriggerSpec, key: String, default: String = "") = (spec.configuration[key] as? JsonPrimitive)?.contentOrNull ?: default
    fun summary(spec: TriggerSpec): String = when (spec.provider) {
        SHARE -> "接收系统分享的文本和附件"
        CALL -> text(spec, "tag").ifBlank { "尚未设置调用标识" }
        MENU -> text(spec, "menuTitle").ifBlank { text(spec, "menuId").ifBlank { "尚未选择菜单项目" } }
        BROWSER -> if (text(spec, "openAfter", "false") == "true")
            "执行成功后继续打开 / ${text(spec, "browserPackage").ifBlank { "每次选择浏览器" }}"
            else "接收 HTTP / HTTPS 链接，不自动续开"
        else -> ""
    }
    fun validate(spec: TriggerSpec, template: Boolean = false) {
        val keys = when (spec.provider) { CALL -> setOf("tag"); MENU -> setOf("menuId", "menuTitle"); BROWSER -> setOf("openAfter", "browserPackage"); SHARE -> emptySet(); else -> error("未知外部触发器") }
        require(spec.configuration.keys.all { it in keys }) { "未知触发参数" }
        spec.configuration.forEach { (key, value) ->
            require(value is JsonPrimitive && value.isString && value.content.length <= 256) { "触发参数无效：$key" }
        }
        if (spec.provider == CALL) require(text(spec, "tag").isNotBlank() || template) { "请输入调用标识" }
        if (spec.provider == MENU) {
            require(text(spec, "menuId").isNotBlank() || template) { "请选择上下文菜单项目" }
            require(text(spec, "menuTitle").length <= 80) { "菜单名称最多 80 字符" }
        }
        if (spec.provider == BROWSER) {
            require(text(spec, "openAfter", "false") in setOf("true", "false") || template) { "续开设置无效" }
            require(text(spec, "browserPackage") != "com.hewei.hukori") { "续开浏览器不能选择应弦" }
        }
    }
    fun matches(spec: TriggerSpec, event: TriggerEvent): Boolean = spec.provider == event.provider && !event.truncated && when (spec.provider) {
        CALL -> text(spec, "tag").isNotBlank() && event.values["callTag"] == JsonPrimitive(text(spec, "tag"))
        MENU -> text(spec, "menuId").isNotBlank() && event.values["menuId"] == JsonPrimitive(text(spec, "menuId"))
        SHARE, BROWSER -> true
        else -> false
    }
    fun contextFields(provider: String): List<ContextFieldDescriptor> {
        fun field(key: String, description: String, type: String = "String") = ContextFieldDescriptor(key, description, type)
        val own = when(provider) {
            SHARE -> listOf(field("sharedText", "分享文本"), field("sharedUri", "第一份附件 URI"), field("sharedUris", "本次全部附件 URI；执行结束后释放", "List"), field("sharedMimeType", "分享内容类型"))
            CALL -> listOf(field("callTag", "本次调用标识"), field("callParams", "外部传入的独立参数字典", "Map"), field("callUri", "本次调用 URI，已移除本机密钥"))
            MENU -> listOf(field("menuId", "菜单稳定标识"), field("menuTitle", "菜单显示名称"), field("selectedText", "用户选中的文本"))
            BROWSER -> listOf(field("url", "完整链接"), field("host", "域名"), field("scheme", "协议"), field("path", "链接路径"), field("query", "查询字符串"))
            else -> emptyList()
        }
        return own + field("sourceAppPkg", "来源应用包名；可能未知，不代表已认证调用身份")
    }
    /** ACTION_SEND_MULTIPLE may carry an EXTRA_TEXT list. Preserve order in sharedText. */
    fun shareText(value: Any?, multiple: Boolean): String {
        val parts = when (value) {
            null -> return ""
            is CharSequence -> listOf(value)
            is List<*> -> {
                require(multiple) { "单项分享文本类型无效" }
                // Even empty segments consume a separator; bound traversal before copying text.
                require(value.size <= MAX_TEXT + 1) { "分享文本段数过多" }
                value
            }
            else -> throw IllegalArgumentException("分享文本类型无效")
        }
        return buildString {
            var first = true
            for (part in parts) {
                if (part == null) continue
                require(part is CharSequence) { "分享文本类型无效" }
                val separator = if (first) 0 else 1
                require(part.length <= MAX_TEXT - length - separator) { "分享文本超过 65536 字符" }
                if (!first) append('\n')
                append(part)
                first = false
            }
        }
    }
    fun validateEvent(event: TriggerEvent) {
        require(event.provider in ids && !event.truncated && event.triggerIds.isEmpty()) { "外部事件类型无效" }
        require(event.id.length in 1..128 && event.userId >= 0)
        val allowed = contextFields(event.provider).map { it.key }.toSet()
        require(event.values.keys.all { it in allowed }) { "未知外部事件字段" }
        event.values.forEach { (key,value) -> when(key) {
            "callParams" -> { require(value is JsonObject && value.size <= 128); DictionaryValues.checkJsonDepth(value.toString(),16) }
            "sharedUris" -> require(value is JsonArray && value.size <= MAX_ATTACHMENTS && value.all { it is JsonPrimitive && it.isString && it.content.length<=4096 })
            else -> require(value is JsonPrimitive && value.isString && value.content.length<=MAX_TEXT)
        } }
        if(event.provider==CALL) require((event.values["callTag"] as? JsonPrimitive)?.content?.isNotBlank()==true && event.values["callParams"] is JsonObject)
        if(event.provider==MENU) require((event.values["menuId"] as? JsonPrimitive)?.content?.isNotBlank()==true)
        if(event.provider==BROWSER) {
            val fields=browserValues((event.values["url"] as? JsonPrimitive)?.content.orEmpty())
            require(fields.all { (key,value) -> event.values[key]==value }) { "链接字段不一致" }
        }
    }
    fun browserValues(raw: String): Map<String, JsonElement> {
        require(raw.length in 1..MAX_TEXT) { "链接为空或过长" }
        val uri = URI(raw)
        require(uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()) { "仅接受完整的 HTTP / HTTPS 链接" }
        return mapOf("url" to JsonPrimitive(raw), "host" to JsonPrimitive(uri.host), "scheme" to JsonPrimitive(uri.scheme.lowercase()), "path" to JsonPrimitive(uri.path.orEmpty()), "query" to JsonPrimitive(uri.rawQuery.orEmpty()))
    }
    data class Call(val tag: String, val token: String, val params: JsonObject, val publicUri: String)
    fun parseCall(raw: String): Call {
        require(raw.length in 1..MAX_TEXT) { "调用链接为空或过长" }
        val uri = URI(raw)
        require(uri.scheme == "hukori" && uri.rawAuthority == "trigger" && uri.path.orEmpty() in setOf("", "/") && uri.fragment == null) { "调用链接格式无效" }
        val pairs = uri.rawQuery.orEmpty().split('&').map { part ->
            val pieces = part.split('=', limit = 2)
            URLDecoder.decode(pieces[0], "UTF-8") to URLDecoder.decode(pieces.getOrElse(1) { "" }, "UTF-8")
        }
        require(pairs.size <= 3 && pairs.map { it.first }.distinct().size == pairs.size && pairs.all { it.first in setOf("tag", "token", "params") }) { "调用参数重复或未知" }
        val query = pairs.toMap()
        val tag = query["tag"].orEmpty()
        val token = query["token"].orEmpty()
        require(tag.isNotBlank() && tag.length <= 256 && token.length in 1..256) { "调用标识或密钥缺失" }
        val json = query["params"] ?: "{}"
        DictionaryValues.checkJsonDepth(json, 16)
        val params = Wire.json.parseToJsonElement(json) as? JsonObject ?: error("params 必须是 JSON 对象")
        require(params.size <= 128) { "外部参数过多" }
        return Call(tag, token, params, "hukori://trigger?tag=${encode(tag)}&params=${encode(params.toString())}")
    }
    fun callLink(tag: String, token: String, params: JsonObject = JsonObject(emptyMap())) =
        "hukori://trigger?tag=${encode(tag)}&token=${encode(token)}&params=${encode(params.toString())}"
    private fun encode(value: String) = URLEncoder.encode(value, "UTF-8")
}

@Serializable data class ContextMenuEntry(val id: String = UUID.randomUUID().toString(), val title: String)
@Serializable data class ContextMenuSettings(
    val entries: List<ContextMenuEntry> = emptyList(), val order: List<String> = emptyList(),
    val applicationOrders: Map<String, List<String>> = emptyMap(),
) {
    fun validate() {
        require(entries.size <= 64 && entries.map { it.id }.distinct().size == entries.size) { "菜单项目重复或超过 64 项" }
        require(entries.all { it.id.length in 1..128 && it.title.isNotBlank() && it.title.length <= 80 }) { "菜单项目无效" }
        require(applicationOrders.size <= 256) { "按应用排序最多 256 项" }
        (listOf(order) + applicationOrders.values).forEach { ranks -> require(ranks.size <= 256 && ranks.distinct().size == ranks.size && ranks.all { it.length in 1..512 }) { "菜单排序无效" } }
    }
    fun orderFor(packageName: String) = applicationOrders[packageName] ?: order
    companion object {
        fun customKey(id: String) = "hukori:$id"
        val systemItems = linkedMapOf("android:16908319" to "全选", "android:16908320" to "剪切", "android:16908321" to "复制", "android:16908322" to "粘贴", "android:16908337" to "以纯文本粘贴", "android:16908341" to "分享", "android:16908353" to "智能操作")
        /** Rank known entries while preserving the relative order of unknown/temporarily absent items. */
        fun <T> sorted(items: List<T>, order: List<String>, key: (T) -> String): List<T> {
            val ranks = order.withIndex().associate { it.value to it.index }
            return items.sortedWith(compareBy { ranks[key(it)] ?: Int.MAX_VALUE })
        }
    }
}

@Serializable data class ExternalOccurrenceSnapshot(val epoch:String, val active:List<String>)

@Serializable data class ExternalExecution(val id: String, val ruleId: String, val triggerIds: List<String>,
    val status: RunStatus = RunStatus.RUNNING, val retired: Boolean = false, val browserPackages: List<String> = emptyList())
@Serializable data class ExternalReceipt(val id: String, val executions: List<ExternalExecution> = emptyList(),
    val complete: Boolean = false, val error: String? = null, val revision: Long = 0) {
    val browsers: Set<String> get() = executions.filter { it.retired && it.status == RunStatus.SUCCESS }.flatMap { it.browserPackages }.toSet()
}

/** Private peer projection; tokens and machine-specific ranks never enter CommandShare. */
@Serializable data class ContextMenuPeerEntry(val id:String,val title:String,val token:String)
@Serializable data class ContextMenuPeerPlan(val userId:Int,val revision:Long,
    val entries:List<ContextMenuPeerEntry> = emptyList(),val order:List<String> = emptyList()) {
    fun validate() {
        require(userId>=0 && revision>=0 && entries.size<=64 && order.size<=256)
        require(entries.map { it.id }.distinct().size==entries.size)
        require(entries.all { it.id.length in 1..128 && it.title.isNotBlank() && it.title.length<=80 && it.token.length in 1..256 })
        require(order.distinct().size==order.size && order.all { it.length in 1..512 })
    }
}
