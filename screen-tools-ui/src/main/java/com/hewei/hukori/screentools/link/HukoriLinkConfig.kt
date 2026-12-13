package com.hewei.hukori.screentools.link

import com.hewei.hukori.model.DictionaryValues
import org.json.JSONObject

object HukoriLinkConfig {
    const val KEY = "hukori_link_config"
    fun validateRuleEdit(value: LinkDispatchRule) {
        require(value.pattern.isNotBlank()) { "请输入匹配规则" }
        if (value.matchType == LinkMatchType.REGEX) Regex(value.pattern, RegexOption.IGNORE_CASE)
        require(value.targetPackage.isNotBlank() || value.resolveShortLink && value.resolveStrategy == LinkResolveStrategy.REDISPATCH) {
            "请选择目标应用，或使用解析后重新匹配"
        }
    }
    fun normalizeDomain(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "请输入域名或链接" }
        val candidate = when {
            trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true) -> trimmed
            trimmed.startsWith("//") -> "https:" + trimmed
            else -> "https://" + trimmed
        }
        val host = try { java.net.URL(candidate).host.lowercase(java.util.Locale.ROOT).removePrefix("www.").trim('.') }
            catch (_: java.net.MalformedURLException) { "" }
        require(host.contains('.') && host.none { it.isWhitespace() }) { "域名或链接无效" }
        return host
    }
    fun read(preferences: JSONObject): LinkConfigBackup = if (!preferences.has(KEY))
        LinkConfigBackup(extracts = LinkExtractPattern.builtinDefaults())
    else decode(preferences.getString(KEY))
    fun decode(text: String): LinkConfigBackup {
        require(text.toByteArray(Charsets.UTF_8).size <= 65_536) { "链接配置超过预算" }
        DictionaryValues.checkJsonDepth(text, 10)
        return requireNotNull(LinkConfigCodec.decode(text)) { "链接配置格式无效" }.also(::validate)
    }
    fun encode(value: LinkConfigBackup): String {
        validate(value)
        return LinkConfigCodec.export(value.rules, value.exempts, value.extracts).also { require(it.toByteArray().size <= 65_536) }
    }
    fun validate(value: LinkConfigBackup) {
        require(value.version == 1 && value.rules.size <= 128 && value.extracts.size <= 128 && value.exempts.size <= 128)
        fun text(value: String?, max: Int) = require(value == null || value.length <= max)
        fun regex(value: String?) { if (!value.isNullOrBlank()) { text(value, 4096); Regex(value) } }
        value.rules.forEach {
            text(it.id, 128); text(it.name, 256); text(it.pattern, 4096); text(it.targetPackage, 255)
            text(it.component, 512); text(it.template, 8192); text(it.iconPath, 4096)
            if (it.matchType == LinkMatchType.REGEX) regex(it.pattern)
            regex(it.extractPattern)
        }
        value.extracts.forEach { text(it.id,128); text(it.name,256); regex(it.pattern) }
        value.exempts.forEach { text(it.id,128); text(it.domain,512); text(it.sourcePackage,255) }
        require(value.rules.map { it.id }.distinct().size == value.rules.size)
        require(value.extracts.map { it.id }.distinct().size == value.extracts.size)
        require(value.exempts.map { it.id }.distinct().size == value.exempts.size)
    }
}
