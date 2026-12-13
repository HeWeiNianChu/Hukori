package com.hewei.hukori.model

import com.google.re2j.Pattern
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

object NotificationHiding {
    const val MIN_RUNTIME_VERSION = 47
    const val HIDE = "system.notification.hide"
    const val RESTORE = "system.notification.restore"
    const val MAX_RULES = 128
    const val MAX_PATTERN = 1024
    const val MAX_PATTERNS = 32
    const val MAX_TEXT = 32768
    const val MAX_CONFIG = 16384
    const val MAX_REGEX_PROGRAM = 4096
    const val MAX_MATCH_WORK = 2_000_000L
    val providers = setOf(HIDE, RESTORE)
    val filterKeys = listOf("packageName", "key", "notificationId", "tag", "channelId", "title", "text")
    val matcherKeys = setOf("packageName", "title", "text")
    private fun text(key: String, label: String, multiline: Boolean = false) = ParameterField(key, label, defaultValue = JsonPrimitive(""), multiline = multiline)
    private fun choice(key: String, label: String, vararg choices: String) = ParameterField(key, label, ParameterType.CHOICE, defaultValue = JsonPrimitive(choices.first()), choices = choices.toList())
    val definitions by lazy {
        val filters = filterKeys.flatMap { key ->
            val label = mapOf("packageName" to "应用包名", "key" to "通知 key", "notificationId" to "通知 ID", "tag" to "通知 tag", "channelId" to "通知渠道", "title" to "标题", "text" to "正文").getValue(key)
            listOf(text(key, "$label（留空不限）", key in matcherKeys)) + if (key in matcherKeys) listOf(
                choice("${key}Mode", "$label 匹配方式", "CONTAINS", "EXACT", "REGEX_CONTAINS", "REGEX_FULL"),
                choice("${key}Combination", "$label 批量条件", "ANY", "ALL")) else emptyList()
        }
        listOf(
            CapabilityDefinition(id = "builtin.$HIDE", name = "隐藏通知", kind = CapabilityKind.ACTION, category = "通知",
                description = "持续隐藏已有及后续匹配通知。全部筛选留空表示全部通知；停用或删除原指令不会解除隐藏。",
                keywords = listOf("通知", "隐藏", "持久化", "静音"), parameters = filters + listOf(
                    text("hideId", "隐藏标识（留空使用当前动作标识）"),
                    ParameterField("persistent", "重启后继续隐藏", ParameterType.BOOLEAN, defaultValue = JsonPrimitive(false)),
                    choice("alerting", "声音与振动", "KEEP", "SILENCE")),
                script = ScriptNode(provider = HIDE), createdAt = 0, outputs = "result：Map，hideId、persistent、status；可将 hideId 用于恢复通知显示"),
            CapabilityDefinition(id = "builtin.$RESTORE", name = "恢复通知显示", kind = CapabilityKind.ACTION, category = "通知",
                description = "解除指定隐藏规则或当前用户全部规则；只恢复仍有效通知的最新内容，仍匹配其他规则的通知继续隐藏。",
                keywords = listOf("通知", "恢复", "隐藏"), parameters = listOf(choice("restoreScope", "恢复范围", "ID", "ALL"), text("hideId", "隐藏标识")),
                script = ScriptNode(provider = RESTORE), createdAt = 0, outputs = "result：Map，status、removedRules")
        )
    }
    fun parse(node: ScriptNode, deferred: Boolean, template: Boolean = false): SystemControlPlan {
        val definition = definitions.single { it.script?.provider == node.provider }
        val raw = definition.parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
        require(raw.keys.all { key -> definition.parameters.any { it.key == key } }) { "未知通知隐藏参数" }
        val values = raw.mapValues { (key, value) ->
            require(value is JsonPrimitive) { "$key 需要标量值" }
            if (key == "persistent") require(!value.isString && value.booleanOrNull != null) { "持久化需要布尔值" }
            else require(value.isString) { "$key 需要文本" }
            value.content
        }
        require(values.values.sumOf { it.length } <= MAX_CONFIG) { "隐藏规则配置超过上限" }
        definition.parameters.filter { it.type == ParameterType.CHOICE }.forEach { require(values[it.key] in it.choices) { "${it.label}无效" } }
        require(values.getValue("hideId").length <= 256) { "隐藏标识最多 256 字符" }
        if (node.provider == HIDE) {
            values["notificationId"]?.takeIf { it.isNotEmpty() && !(deferred && InputReferences.mayDeferValidation(it)) }?.let { require(it.toIntOrNull() != null) { "通知 ID 需要整数" } }
            matcherKeys.forEach { key ->
                val patterns = values.getValue(key).lines().filter(String::isNotBlank)
                require(patterns.size <= MAX_PATTERNS && patterns.all { it.length <= MAX_PATTERN }) { "每个匹配字段最多 $MAX_PATTERNS 行，每行最多 $MAX_PATTERN 字符" }
                if (values.getValue("${key}Mode").startsWith("REGEX")) patterns.filterNot { deferred && InputReferences.mayDeferValidation(it) }.forEach {
                    try { Pattern.compile(it) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("隐藏通知正则无效或含不支持的语法：${e.message}", e) }
                }
            }
        } else if (!template && values["restoreScope"] == "ID") require(values.getValue("hideId").isNotBlank()) { "请填写要解除的隐藏标识" }
        if (node.provider == HIDE && !deferred && !template) NotificationHideMatcher(values)
        return SystemControlPlan(node.provider, node.id, values)
    }
}

@Serializable data class NotificationHideRule(val id: String, val user: Int, val nodeId: String,
    val persistent: Boolean, val bootId: String, val filters: Map<String, String>, val silence: Boolean = false,
    val revision: String = "", val commandId: String = "")
@Serializable data class NotificationHideListing(val rules: List<NotificationHideRule>, val ready: Boolean, val failure: String? = null)

/** Notification data only; never owns a system notification or its PendingIntents. */
data class HiddenNotificationData(val user: Int, val key: String, val packageName: String, val id: Int,
    val tag: String?, val channel: String?, val title: String, val text: String)

/** Conservative operation budget shared by all rules for one notification. No timers or I/O. */
class NotificationMatchBudget(private var remaining: Long = NotificationHiding.MAX_MATCH_WORK) {
    fun consume(work: Long) {
        require(work >= 0 && work <= remaining) { "通知匹配计算超过上限，请减少规则或正则复杂度" }
        remaining -= work
    }
}

class NotificationHideMatcher(private val values: Map<String, String>) {
    private class TextMatch(val patterns: List<String>, val mode: String, val all: Boolean) {
        val compiled = if (mode.startsWith("REGEX")) patterns.map(Pattern::compile) else emptyList()
        init { require(compiled.sumOf { it.programSize() } <= NotificationHiding.MAX_REGEX_PROGRAM) { "隐藏规则正则过于复杂" } }
        fun matches(value: String, budget: NotificationMatchBudget): Boolean {
            if (patterns.isEmpty()) return true
            require(value.length <= NotificationHiding.MAX_TEXT) { "通知匹配文本超过 ${NotificationHiding.MAX_TEXT} 字符，无法确定是否匹配" }
            fun one(i: Int): Boolean {
                budget.consume(if (compiled.isEmpty()) value.length.toLong() + patterns[i].length
                    else (value.length.toLong() + 1) * compiled[i].programSize())
                return when (mode) {
                "EXACT" -> value == patterns[i]
                "CONTAINS" -> value.contains(patterns[i])
                "REGEX_CONTAINS" -> compiled[i].matcher(value).find()
                "REGEX_FULL" -> compiled[i].matcher(value).matches()
                else -> error("未知匹配方式")
                }
            }
            return if (all) patterns.indices.all(::one) else patterns.indices.any(::one)
        }
    }
    private val notificationId = values["notificationId"]?.takeIf(String::isNotEmpty)?.let {
        requireNotNull(it.toIntOrNull()) { "通知 ID 需要整数" }
    }
    private val text = NotificationHiding.matcherKeys.associateWith { key -> TextMatch(values[key].orEmpty().lines().filter(String::isNotBlank), values["${key}Mode"] ?: "CONTAINS", values["${key}Combination"] == "ALL") }
    fun matches(data: HiddenNotificationData, budget: NotificationMatchBudget = NotificationMatchBudget()): Boolean {
        fun exact(key: String, actual: String?) = values[key].isNullOrEmpty() || values[key] == actual
        return exact("key", data.key) && (notificationId == null || notificationId == data.id) && exact("tag", data.tag) && exact("channelId", data.channel) &&
            text.getValue("packageName").matches(data.packageName, budget) && text.getValue("title").matches(data.title, budget) && text.getValue("text").matches(data.text, budget)
    }
}
