package com.hewei.hukori.screentools.worker

import com.hewei.hukori.screentools.link.*
import com.hewei.hukori.screentools.search.config.SearchEngine
import kotlinx.serialization.json.Json
import org.json.JSONObject

/** Item edits merge into the latest stored collection; independent sessions and hit counters survive. */
internal class HukoriToolSettingsStore(private val repository: HukoriToolRepository) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    fun update(operation: String, input: JSONObject, beforeEngineWrite: () -> Unit = {}) {
        if (operation == "engineSettings") engines(input, beforeEngineWrite) else links(input)
    }
    private fun ids(input: JSONObject): List<String> = input.getJSONArray("ids").let { values ->
        require(values.length() <= 128)
        List(values.length()) { values.getString(it).also { id -> require(id.length in 1..128) } }.also {
            require(it.distinct().size == it.size)
        }
    }
    private fun engines(input: JSONObject, beforeWrite: () -> Unit) {
        val action = input.getString("action")
        if (action == "default") {
            val tag = input.getString("id")
            synchronized(repository) {
                val values = requireNotNull(SearchEngine.toModelList(repository.preferences().optString("search_engines", "[]")))
                require(values.any { it.tag == tag }) { "搜索引擎已不存在" }
                repository.setPreference("key_default_engine_tag", tag)
            }
            return
        }
        repository.updatePreference("search_engines") { old ->
            val values = requireNotNull(SearchEngine.toModelList(old as? String ?: "[]")).toMutableList()
            when (action) {
                "save" -> {
                    val value = requireNotNull(SearchEngine.toModel(input.getString("value")))
                    val index = values.indexOfFirst { it.tag == value.tag }
                    if (input.has("expected")) {
                        check(index >= 0 && values[index].toJson() == input.getString("expected")) { "该搜索引擎已被修改，请重新打开后编辑" }
                        values[index] = value
                    } else { check(index < 0); values.add(value) }
                }
                "show" -> {
                    val value = requireNotNull(values.find { it.tag == input.getString("id") }) { "搜索引擎已不存在" }
                    value.showInSearchEngineList = input.getBoolean("enabled")
                }
                "delete" -> { val selected = ids(input).toSet(); values.removeAll { it.tag in selected } }
                "order" -> {
                    val order = ids(input)
                    check(order.all { id -> values.any { it.tag == id } }) { "搜索引擎列表已变化" }
                    values.sortBy { order.indexOf(it.tag).takeIf { n -> n >= 0 } ?: Int.MAX_VALUE }
                }
                "import" -> {
                    val incoming = requireNotNull(SearchEngine.toModelList(input.getString("value"))) { "搜索引擎 JSON 无效" }
                    SearchEngine.validate(incoming)
                    incoming.forEach { it.tag = java.util.UUID.randomUUID().toString(); values.add(it) }
                }
                else -> error("未知搜索引擎配置操作")
            }
            SearchEngine.validate(values)
            SearchEngine.toJsonList(values).also { beforeWrite() }
        }
    }
    private fun links(input: JSONObject) {
        repository.updatePreference(HukoriLinkConfig.KEY) { old ->
            val config = if (old == null) LinkConfigBackup(extracts = LinkExtractPattern.builtinDefaults()) else HukoriLinkConfig.decode(old as String)
            val action = input.getString("action")
            val kind = input.optString("kind", "rule")
            val next = when (action) {
                "import" -> {
                    val incoming = HukoriLinkConfig.decode(input.getString("value"))
                    LinkConfigCodec.merge(config.rules, config.exempts, config.extracts, incoming).first
                }
                "order" -> {
                    val order = ids(input)
                    check(order.all { id -> config.rules.any { it.id == id } }) { "链接规则已变化" }
                    config.copy(rules = config.rules.sortedBy { order.indexOf(it.id).takeIf { n -> n >= 0 } ?: Int.MAX_VALUE }
                        .mapIndexed { index, value -> value.copy(priority = index) })
                }
                "delete" -> {
                    val selected = ids(input).toSet()
                    when (kind) {
                        "rule" -> config.copy(rules = config.rules.filterNot { it.id in selected })
                        "exempt" -> config.copy(exempts = config.exempts.filterNot { it.id in selected })
                        "extract" -> config.copy(extracts = config.extracts.filterNot { it.id in selected && !it.isBuiltin })
                        else -> error("未知链接条目")
                    }
                }
                "toggle" -> {
                    val id = input.getString("id"); val enabled = input.getBoolean("enabled")
                    when (kind) {
                        "rule" -> config.copy(rules = config.rules.map { if (it.id == id) it.copy(isEnabled = enabled) else it })
                        "exempt" -> config.copy(exempts = config.exempts.map { if (it.id == id) it.copy(isEnabled = enabled) else it })
                        "extract" -> config.copy(extracts = config.extracts.map { if (it.id == id) it.copy(isEnabled = enabled) else it })
                        else -> error("未知链接条目")
                    }
                }
                "save" -> when (kind) {
                    "rule" -> {
                        val value = json.decodeFromString(LinkDispatchRule.serializer(), input.getString("value"))
                        HukoriLinkConfig.validateRuleEdit(value)
                        val found = config.rules.find { it.id == value.id }
                        val expected = input.optString("expected").takeIf { it.isNotEmpty() }?.let { json.decodeFromString(LinkDispatchRule.serializer(), it) }
                        check(if (expected == null) found == null else found?.copy(hitCount = expected.hitCount, lastHitAt = expected.lastHitAt, priority = expected.priority) == expected) {
                            "该链接规则已被修改，请重新打开后编辑"
                        }
                        val saved = value.copy(hitCount = found?.hitCount ?: 0, lastHitAt = found?.lastHitAt ?: 0,
                            priority = found?.priority ?: ((config.rules.maxOfOrNull { it.priority } ?: -1) + 1))
                        config.copy(rules = config.rules.filterNot { it.id == value.id } + saved)
                    }
                    "extract" -> {
                        val value = json.decodeFromString(LinkExtractPattern.serializer(), input.getString("value"))
                        val found = config.extracts.find { it.id == value.id }
                        val expected = if (input.has("expected")) json.decodeFromString(LinkExtractPattern.serializer(), input.getString("expected")) else null
                        check(if (expected == null) found == null else found == expected) { "该提取规则已被修改，请重新打开后编辑" }
                        require(value.pattern.isNotBlank()) { "请输入提取规则" }
                        Regex(value.pattern)
                        check(value.isBuiltin == (found?.isBuiltin ?: false))
                        config.copy(extracts = config.extracts.map { if (it.id == value.id) value else it } + if (found == null) listOf(value) else emptyList())
                    }
                    "exempt" -> {
                        val decoded = json.decodeFromString(LinkExemptDomain.serializer(), input.getString("value"))
                        val value = decoded.copy(domain = HukoriLinkConfig.normalizeDomain(decoded.domain))
                        val found = config.exempts.find { it.id == value.id }
                        val expected = if (input.has("expected")) json.decodeFromString(LinkExemptDomain.serializer(), input.getString("expected")) else null
                        check(if (expected == null) found == null else found == expected) { "该豁免域名已被修改，请重新打开后编辑" }
                        require(config.exempts.none { it.id != value.id && it.domain.equals(value.domain, true) && it.sourcePackage == value.sourcePackage }) { "该豁免域名已存在" }
                        config.copy(exempts = config.exempts.filterNot { it.id == value.id } + value)
                    }
                    else -> error("未知链接条目")
                }
                else -> error("未知链接配置操作")
            }
            HukoriLinkConfig.encode(next)
        }
    }
}
