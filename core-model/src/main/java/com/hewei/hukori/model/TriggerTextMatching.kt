package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable enum class TextMatchMode { EXACT, CONTAINS, REGEX_CONTAINS, REGEX_FULL }
@Serializable enum class MatchCombination { ANY, ALL }
@Serializable data class TextMatchSpec(
    val patterns: List<String> = emptyList(),
    val mode: TextMatchMode = TextMatchMode.CONTAINS,
    val combination: MatchCombination = MatchCombination.ANY,
)
data class TriggerTextField(val key: String, val label: String)

object TriggerTextMatching {
    const val MIN_RUNTIME_VERSION = 15
    private val regexes = object : LinkedHashMap<String, Regex>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex>?) = size > 256
    }
    private fun regex(pattern: String): Regex = synchronized(regexes) { regexes.getOrPut(pattern) { Regex(pattern) } }
    fun fields(provider: String): List<TriggerTextField> {
        fun fields(vararg entries: Pair<String, String>) = entries.map { TriggerTextField(it.first, it.second) }
        val specific = when (provider) {
            in FileMediaTriggers.files -> fields("path" to "路径筛选", "fileName" to "文件名筛选")
            in FileMediaTriggers.media -> fields("uri" to "媒体 URI", "path" to "媒体路径", "fileName" to "文件名", "volume" to "存储卷", "packageName" to "媒体所有者包名")
            FileMediaTriggers.DOWNLOAD -> fields("packageName" to "提交应用包名", "fileName" to "文件名", "uri" to "下载结果 URI")
            ExternalTriggers.SHARE -> fields("sharedText" to "分享文本", "sharedMimeType" to "内容类型", "sourceAppPkg" to "来源应用包名")
            ExternalTriggers.CALL -> fields("sourceAppPkg" to "来源应用包名")
            ExternalTriggers.MENU -> fields("selectedText" to "选中文本", "sourceAppPkg" to "来源应用包名")
            ExternalTriggers.BROWSER -> fields("url" to "链接", "host" to "域名", "sourceAppPkg" to "来源应用包名")
            ApplicationTriggers.ACTIVITY -> fields("componentName" to "Activity 组件或完整类名")
            ApplicationTriggers.PROCESS -> fields("processName" to "进程名称")
            ApplicationTriggers.NOTIFICATION -> fields("title" to "通知标题", "text" to "通知正文", "notificationId" to "通知 ID", "tag" to "通知标记", "channelId" to "通知渠道")
            StateTriggers.WIFI_CONNECTION -> fields("ssid" to "Wi-Fi 名称", "bssid" to "BSSID")
            StateTriggers.BLUETOOTH_CONNECTION -> fields("deviceName" to "设备名称", "deviceAddress" to "设备地址")
            DeviceTriggers.USB -> fields("deviceName" to "设备名称", "productName" to "产品名称", "manufacturerName" to "制造商", "vendorId" to "厂商 ID", "productId" to "产品 ID")
            ScreenTriggers.HEADSET -> fields("name" to "耳机名称", "address" to "耳机地址")
            DeviceTriggers.CLIPBOARD -> fields("text" to "剪贴板文本", "sourcePackage" to "来源应用包名", "mimeTypes" to "内容类型", "uri" to "内容 URI")
            TelephonyTriggers.SMS -> fields("sender" to "发件人", "body" to "短信正文")
            in TelephonyTriggers.calls -> fields("number" to "对方号码")
            Providers.BROADCAST -> fields("action" to "广播 Action", "senderPackage" to "发送方包名", "targetPackage" to "目标包名")
            Providers.SETTING -> fields("oldValue" to "旧值", "newValue" to "新值")
            else -> emptyList()
        }
        return (if(provider in ApplicationTriggers.ids || provider == ScreenshotTriggers.ID) fields("packageName" to "应用包名") else emptyList()) + specific
    }
    private fun activeMatchers(spec: TriggerSpec): Map<String, TextMatchSpec> =
        if (spec.provider == Providers.BROADCAST && spec.broadcast.mode == BroadcastMode.RECEIVER)
            spec.textMatchers + ("action" to TextMatchSpec(spec.broadcast.receiverActions, TextMatchMode.EXACT))
        else spec.textMatchers
    fun effective(spec: TriggerSpec, field: String): TextMatchSpec {
        if (spec.provider == Providers.BROADCAST && spec.broadcast.mode == BroadcastMode.RECEIVER && field == "action")
            return TextMatchSpec(spec.broadcast.receiverActions, TextMatchMode.EXACT)
        spec.textMatchers[field]?.let { return it }
        val legacyKey = if (field == "componentName") "component" else field
        val raw = when (spec.provider) {
            Providers.BROADCAST -> when (field) {
                "action" -> return TextMatchSpec(spec.broadcast.actions.toList(), TextMatchMode.EXACT)
                "senderPackage" -> spec.broadcast.senderPackage
                "targetPackage" -> spec.broadcast.targetPackage
                else -> ""
            }
            Providers.SETTING -> when(field) {
                "oldValue" -> if (spec.setting.matchOld) spec.setting.oldValue.orEmpty() else ""
                "newValue" -> if (spec.setting.matchNew) spec.setting.newValue.orEmpty() else ""
                else -> ""
            }
            else -> (spec.configuration[legacyKey] as? JsonPrimitive)?.contentOrNull.orEmpty()
        }
        if(spec.provider == Providers.SETTING && raw.isEmpty() &&
            (field == "oldValue" && spec.setting.matchOld && spec.setting.oldValue == "" || field == "newValue" && spec.setting.matchNew && spec.setting.newValue == ""))
            return TextMatchSpec(listOf("^$"), TextMatchMode.REGEX_FULL)
        val mode = when {
            spec.provider == ApplicationTriggers.PROCESS && ApplicationTriggers.text(spec, "processMode", "EXACT") == "REGEX" -> TextMatchMode.REGEX_FULL
            spec.provider == ApplicationTriggers.NOTIFICATION && field in setOf("title", "text") ->
                if (ApplicationTriggers.text(spec, "textMode", "CONTAINS") == "REGEX") TextMatchMode.REGEX_CONTAINS else TextMatchMode.CONTAINS
            spec.provider == DeviceTriggers.CLIPBOARD -> TextMatchMode.CONTAINS
            spec.provider == TelephonyTriggers.SMS && field == "body" -> TextMatchMode.CONTAINS
            else -> TextMatchMode.EXACT
        }
        return TextMatchSpec(listOf(raw).filter(String::isNotBlank), mode)
    }
    fun withMatch(spec: TriggerSpec, key: String, value: TextMatchSpec): TriggerSpec {
        if (spec.provider == Providers.BROADCAST && spec.broadcast.mode == BroadcastMode.RECEIVER && key == "action")
            return spec.copy(broadcast = spec.broadcast.copy(receiverActions = value.patterns))
        val base = spec.copy(textMatchers = spec.textMatchers + (key to value))
        return when (spec.provider) {
            Providers.BROADCAST -> base.copy(broadcast = base.broadcast.let { when (key) {
                "action" -> it.copy(actions = emptySet())
                "senderPackage" -> it.copy(senderPackage = "")
                "targetPackage" -> it.copy(targetPackage = "")
                else -> it
            } })
            Providers.SETTING -> base.copy(setting = base.setting.let { when (key) {
                "oldValue" -> it.copy(matchOld = false)
                "newValue" -> it.copy(matchNew = false)
                else -> it
            } })
            else -> base.copy(configuration = base.configuration - if (key == "componentName") "component" else key)
        }
    }
    fun validate(spec: TriggerSpec, template: Boolean = false) {
        val known = fields(spec.provider).map { it.key }.toSet()
        require(spec.textMatchers.keys.all { it in known }) { "此触发器不支持指定的文本匹配字段" }
        // Inactive mode drafts keep their input budget without validating their active semantics.
        (spec.textMatchers.entries + activeMatchers(spec).entries).forEach { (key, match) ->
            require(match.patterns.size <= 64 && match.patterns.all { it.length <= 2048 }) { "${knownLabel(spec.provider, key)}：最多 64 条，每条最多 2048 字符" }
        }
        activeMatchers(spec).forEach { (key, match) ->
            if (match.mode in setOf(TextMatchMode.REGEX_FULL, TextMatchMode.REGEX_CONTAINS)) match.patterns.filter(String::isNotBlank).forEach {
                require(InputReferences.mayDeferValidation(it) || template && "{{" in it || runCatching { regex(it) }.isSuccess) { "${knownLabel(spec.provider, key)}：正则表达式无效" }
            }
        }
    }
    private fun knownLabel(provider: String, key: String) = fields(provider).find { it.key == key }?.label ?: key
    fun matches(match: TextMatchSpec, values: List<String>, truncated: Boolean = false): Boolean = evaluate(match, values, truncated, ::regex)
    private fun evaluate(match: TextMatchSpec, values: List<String>, truncated: Boolean, regex: (String) -> Regex): Boolean {
        val patterns = match.patterns.filter(String::isNotBlank)
        if (patterns.isEmpty()) return true
        if (values.isEmpty() || truncated) return false
        fun test(pattern: String) = values.any { value -> when (match.mode) {
            TextMatchMode.EXACT -> value == pattern
            TextMatchMode.CONTAINS -> value.contains(pattern)
            TextMatchMode.REGEX_CONTAINS -> runCatching { regex(pattern).containsMatchIn(value) }.getOrDefault(false)
            TextMatchMode.REGEX_FULL -> runCatching { regex(pattern).matches(value) }.getOrDefault(false)
        } }
        return if (match.combination == MatchCombination.ALL) patterns.all(::test) else patterns.any(::test)
    }
    fun prepare(spec: TriggerSpec, references: ((TriggerEvent) -> InputReferences.Source)? = null): (TriggerEvent) -> Boolean {
        validate(spec)
        val matchers = activeMatchers(spec)
        val compiled = matchers.values.filter { it.mode in setOf(TextMatchMode.REGEX_FULL, TextMatchMode.REGEX_CONTAINS) }
            .flatMap { it.patterns }.filter { it.isNotBlank() && !InputReferences.mayDeferValidation(it) }.distinct().associateWith(::regex)
        val dynamic=matchers.values.any { it.patterns.any(InputReferences::mayDeferValidation) }
        return { event ->
            val source=if(dynamic) references?.invoke(event) else null
            val effective=if(source==null) spec else spec.copy(textMatchers=matchers.mapValues { (_,match) ->
                match.copy(patterns=match.patterns.map { InputReferences.render(InputReferences.resolve(it,source).value) })
            })
            val prepared = if (source != null && spec.provider == Providers.BROADCAST && spec.broadcast.mode == BroadcastMode.RECEIVER)
                effective.copy(broadcast = effective.broadcast.copy(receiverActions = effective.textMatchers.getValue("action").patterns)) else effective
            evaluate(prepared, event, { compiled[it] ?: regex(it) }, if (source == null) matchers else prepared.textMatchers)
        }
    }
    fun matches(spec: TriggerSpec, event: TriggerEvent): Boolean = evaluate(spec, event, ::regex)
    private fun evaluate(spec: TriggerSpec, event: TriggerEvent, regex: (String) -> Regex,
        matchers: Map<String, TextMatchSpec> = activeMatchers(spec)): Boolean = matchers.all { (key, match) ->
        fun strings(value: JsonElement?): List<String> = when(value) {
            null, JsonNull -> emptyList()
            is JsonArray -> value.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            is JsonPrimitive -> listOfNotNull(value.contentOrNull)
            else -> emptyList()
        }
        var values = if (spec.provider == DeviceTriggers.CLIPBOARD && key in setOf("text", "uri")) {
            (event.values["items"] as? JsonArray)?.flatMap { strings((it as? JsonObject)?.get(key)) }
                ?: strings(event.values[key])
        } else strings(event.values[key])
        if(key == "componentName" && match.mode == TextMatchMode.EXACT) values = values.flatMap { component ->
            val pkg=component.substringBefore('/')
            val cls=component.substringAfter('/',component).let { if(it.startsWith('.')) pkg+it else it }
            listOf(component, cls, "$pkg/$cls", "$pkg/${cls.removePrefix(pkg)}")
        }.distinct()
        val prepared = if (match.mode == TextMatchMode.EXACT && key in setOf("bssid", "deviceAddress", "address")) {
            values = values.map(StateTriggers::address)
            match.copy(patterns = match.patterns.map(StateTriggers::address))
        } else match
        evaluate(prepared, values, event.truncated, regex)
    }
}
