package com.hewei.hukori.model

import kotlinx.serialization.json.*

object GlobalClipboardCapabilities {
    const val MIN_RUNTIME_VERSION = 72
    const val PANEL = "system.clipboard.panel"
    const val CLEAR = "system.clipboard.clear"
    const val ADD = "system.clipboard.history.add"
    const val READ = "system.clipboard.history.read"
    const val EDIT = "system.clipboard.history.edit"
    const val PIN = "system.clipboard.history.pin"
    const val APPLY = "system.clipboard.history.apply"
    const val DELETE = "system.clipboard.history.delete"
    const val DEDUPLICATE = "system.clipboard.history.deduplicate"
    const val ITEM_MATCH = "system.clipboard.history.item.match"
    const val CONTAINS = "system.clipboard.history.contains"
    const val COUNT_MATCH = "system.clipboard.history.count.match"
    const val SOURCE_MATCH = "system.clipboard.history.source.match"
    val actions = setOf(PANEL, CLEAR, ADD, READ, EDIT, PIN, APPLY, DELETE, DEDUPLICATE)
    val conditions = setOf(ITEM_MATCH, CONTAINS, COUNT_MATCH, SOURCE_MATCH)
    val providers = actions + conditions
    val pages = setOf(ADD, READ, EDIT, DELETE, ITEM_MATCH, CONTAINS, SOURCE_MATCH)
    val definitions: List<CapabilityDefinition> by lazy {
        fun text(key: String, title: String, default: String = "", multiline: Boolean = false) =
            ParameterField(key, title, defaultValue = JsonPrimitive(default), multiline = multiline)
        fun choice(key: String, title: String, vararg values: String) =
            ParameterField(key, title, ParameterType.CHOICE, defaultValue = JsonPrimitive(values.first()), choices = values.toList())
        val scope = choice("scope", "排序范围", "DEFAULT", "CHRONO", "PINNED", "UNPINNED")
        val locator = listOf(choice("target", "条目定位", "BY_INDEX", "BY_ID", "LATEST"), scope,
            text("index", "序号（从 1 开始，负数倒数）", "1"), text("entryId", "条目 ID"))
        val source = listOf(text("packages", "来源应用包名（每行一个）", multiline = true),
            text("applicationSetIds", "来源应用集 ID（每行一个）", multiline = true),
            choice("matchField", "应用匹配", "EITHER", "SOURCE", "FOREGROUND"))
        val filter = listOf(text("text", "匹配文字（每行一条，留空不限）", multiline = true),
            choice("textMode", "文字匹配方式", "CONTAINS", "EXACT", "REGEX_CONTAINS", "REGEX_FULL"),
            choice("textCombination", "多项匹配", "ANY", "ALL"),
            choice("kind", "内容类型", "ANY", "TEXT", "LINK", "HTML", "IMAGE", "URI", "INTENT", "MIXED"),
            choice("pinned", "置顶状态", "ANY", "ON", "OFF")) + source + listOf(
            choice("time", "时间范围", "ANY", "RECENT", "OLDER"), text("age", "时长", "5"),
            choice("timeUnit", "时间单位", "MINUTES", "SECONDS", "HOURS"))
        fun item(id: String, name: String, fields: List<ParameterField>, description: String) = CapabilityDefinition(
            id = "builtin.$id", name = name, category = "剪贴板", kind = if (id in conditions) CapabilityKind.CONDITION else CapabilityKind.ACTION,
            icon = "material:ContentPaste", keywords = listOf("剪贴板", "粘贴板", "历史", "全局剪贴板", "置顶", "去重", "第几条", name),
            description = description, parameters = fields, script = ScriptNode(provider = id), outputs = output(id), createdAt = 0)
        listOf(
            item(PANEL, "显示全局剪贴板", listOf(choice("clickAction", "单击行为", "FOLLOW_SETTING", "PASTE_AND_CLOSE", "COPY_AND_CLOSE", "PASTE_KEEP_OPEN"),
                choice("initialTab", "初始视图", "ALL", "PINNED", "IMAGE"), choice("theme", "主题", "APP", "LIGHT", "DARK"),
                choice("heightPercent", "初始高度", "FOLLOW_SETTING", "45", "55", "65"), choice("waitResult", "等待选择结果", "OFF", "ON"),
                text("windowType", "窗口类型", "2038"), choice("capture", "截图保护", "FOLLOW_SETTING", "NORMAL", "SECURE")),
                "在当前应用上方显示历史，未找到可编辑焦点时保留已复制内容。"),
            item(CLEAR, "清空系统剪贴板", emptyList(), "清空当前用户的系统剪贴板，保留历史。"),
            item(ADD, "新增剪贴板内容", listOf(choice("type", "内容类型", "TEXT", "IMAGE"), text("text", "内容", multiline = true),
                text("image", "图片路径 / URI / 引用"), text("label", "备注"), choice("pinned", "置顶", "OFF", "ON"),
                choice("deduplicate", "重复内容", "FOLLOW_SETTING", "DEDUPLICATE", "ALWAYS_ADD"), choice("syncSystem", "同时写入系统剪贴板", "OFF", "ON")), "新增历史，可独立于系统主剪贴板保存。"),
            item(READ, "读取剪贴板历史", listOf(choice("mode", "读取方式", "BY_INDEX", "LATEST", "BY_ID", "SEARCH"), scope,
                text("index", "序号（从 1 开始，负数倒数）", "1"), text("entryId", "条目 ID"), text("limit", "最多返回条数", "10")) + filter, "按序号、ID 或筛选读取，未找到与读取失败分开返回。"),
            item(EDIT, "编辑剪贴板条目", locator + listOf(text("newText", "新内容", multiline = true), choice("syncSystem", "同时写入系统剪贴板", "OFF", "ON"),
                choice("deduplicate", "重复内容", "FOLLOW_SETTING", "DEDUPLICATE", "ALWAYS_ADD")), "编辑文字或 HTML 条目，编辑后保存为纯文字。"),
            item(PIN, "置顶剪贴板条目", locator + choice("operation", "操作", "PIN", "UNPIN", "TOGGLE"), "置顶配额独立于普通历史容量。"),
            item(APPLY, "应用历史剪贴板条目", locator + listOf(choice("mode", "操作", "COPY", "PASTE"), choice("restoreClipboard", "粘贴后还原系统剪贴板", "OFF", "ON")), "写回历史条目，可粘贴到当前焦点输入框。"),
            item(DELETE, "删除剪贴板历史", listOf(choice("mode", "删除方式", "BY_INDEX", "BY_ID", "MATCH", "CLEAR_UNPINNED", "CLEAR_ALL"), scope,
                text("index", "序号", "1"), text("entryId", "条目 ID"), choice("protectPinned", "保护置顶条目", "ON", "OFF")) + filter, "按条目或筛选删除；清空全部会删除置顶条目。"),
            item(DEDUPLICATE, "去重整理剪贴板", listOf(choice("keepStrategy", "保留策略", "KEEP_LATEST", "KEEP_PINNED_FIRST")), "合并相同内容的复制次数与置顶状态。"),
            item(ITEM_MATCH, "剪贴板第 N 条匹配", listOf(scope, text("index", "序号（从 1 开始）", "1"), choice("expectation", "判断方式", "MATCH_FIELDS", "EXISTS", "NOT_EXISTS")) + filter, "不存在时返回 false，NOT_EXISTS 返回 true；服务不可用时报错。"),
            item(CONTAINS, "剪贴板历史包含内容", listOf(scope, text("recentCount", "最近条数（0 为全部）", "0"),
                choice("expectation", "命中数量", "AT_LEAST_ONE", "NONE", "AT_LEAST_N"), text("count", "至少命中条数", "1")) + filter, "全文检索，不用被裁剪的预览代替完整内容。"),
            item(COUNT_MATCH, "剪贴板历史数量匹配", listOf(scope, choice("compare", "比较", "GE", "EQ", "NE", "GT", "LE", "LT"), text("count", "数量", "1")) + source +
                listOf(choice("time", "时间范围", "ANY", "RECENT", "OLDER"), text("age", "时长", "5"), choice("timeUnit", "时间单位", "MINUTES", "SECONDS", "HOURS")), "按当前用户的权威历史数量判断。"),
            item(SOURCE_MATCH, "剪贴板来源应用匹配", listOf(choice("target", "目标条目", "LATEST", "BY_INDEX"), scope, text("index", "序号", "1")) + source, "区分写入应用与捕获时前台应用，未知身份不猜测。"),
        )
    }

    fun activeField(provider: String, key: String, raw: Map<String, JsonElement>): Boolean {
        if (provider !in providers) return true
        fun value(name: String, default: String = "") = (raw[name] as? JsonPrimitive)?.content ?: default
        val mode = value(if (provider in setOf(READ, DELETE)) "mode" else "target", "BY_INDEX")
        return when (key) {
            "image" -> value("type", "TEXT") == "IMAGE"
            "index" -> provider == ITEM_MATCH || mode == "BY_INDEX"
            "entryId" -> mode == "BY_ID"
            "limit" -> mode == "SEARCH"
            "age", "timeUnit" -> value("time", "ANY") != "ANY" && when (provider) {
                READ -> mode == "SEARCH"
                DELETE -> mode == "MATCH"
                ITEM_MATCH -> value("expectation", "MATCH_FIELDS") == "MATCH_FIELDS"
                else -> true
            }
            "count" -> provider != CONTAINS || value("expectation", "AT_LEAST_ONE") == "AT_LEAST_N"
            "restoreClipboard" -> value("mode", "COPY") == "PASTE"
            "text", "textMode", "textCombination", "kind", "pinned", "packages", "applicationSetIds", "matchField", "time" -> when (provider) {
                ADD -> key != "text" || value("type", "TEXT") == "TEXT"
                READ -> mode == "SEARCH"
                DELETE -> mode == "MATCH"
                ITEM_MATCH -> value("expectation", "MATCH_FIELDS") == "MATCH_FIELDS"
                else -> true
            }
            else -> true
        }
    }

    fun parse(node: ScriptNode, deferred: Boolean = false, template: Boolean = false): SystemControlPlan {
        val definition = definitions.single { it.script?.provider == node.provider }
        val raw = definition.parameters.associate { it.key to it.defaultValue } + node.configuration + node.boundParameters
        require(raw.keys.all { key -> definition.parameters.any { it.key == key } }) { "未知全局剪贴板参数" }
        val values = raw.mapValues { (key, value) ->
            require(value is JsonPrimitive && value.isString && value.content.length <= if (key == "image") DeviceInteractions.MAX_IMAGE_TEXT else GlobalClipboardLimits.TEXT_CHARS)
            value.content
        }
        fun dynamic(key: String) = deferred && InputReferences.mayDeferValidation(values[key].orEmpty())
        fun number(key: String, range: LongRange) {
            if (key !in values || !activeField(node.provider, key, raw) || dynamic(key)) return
            require(values[key]?.toLongOrNull()?.let { it in range } == true) { "$key 超出允许范围" }
        }
        definition.parameters.filter { it.type == ParameterType.CHOICE }.forEach { require(values[it.key] in it.choices) { "${it.label}无效" } }
        number("index", if (node.provider == ITEM_MATCH) 1L..5100L else -5100L..5100L)
        if (activeField(node.provider, "index", raw) && "index" in values && !dynamic("index")) require(values["index"] != "0") { "序号从 1 开始" }
        number("limit", 1L..50L); number("count", 0L..5100L); number("recentCount", 0L..5100L)
        number("age", 1L..52560000L); number("windowType", 2000L..2999L)
        if (!template && activeField(node.provider, "entryId", raw) && "entryId" in values && !dynamic("entryId")) require(values["entryId"].orEmpty().matches(Regex("[A-Za-z0-9-]{1,64}"))) { "条目 ID 无效" }
        if ("textMode" in values && activeField(node.provider, "text", raw)) {
            val patterns = values.getValue("text").lines().filter(String::isNotBlank)
            require(patterns.size <= 64 && patterns.all { it.length <= 2048 })
            if (values.getValue("textMode").startsWith("REGEX")) patterns.filterNot { deferred && InputReferences.mayDeferValidation(it) }.forEach {
                try { Regex(it) } catch (failure: StackOverflowError) {
                    throw IllegalArgumentException("正则表达式嵌套过深", failure)
                }
            }
        }
        if (node.provider == ADD && values["type"] == "IMAGE" && !template && !dynamic("image")) DeviceInteractions.validateImage(values.getValue("image"))
        if (!dynamic("packages")) values["packages"]?.lineSequence()?.filter(String::isNotBlank)?.forEach { require(ApplicationReference.validApplication(it.trim())) { "应用包名无效" } }
        return SystemControlPlan(node.provider, node.id, values.filter { activeField(node.provider, it.key, raw) })
    }

    fun output(id: String) = if (id in conditions) "result：Boolean，服务不可用时报错。" else when (id) {
        PANEL -> "result：Map，action（shown / selected / dismissed）、entryId、text、type、sourcePackage、pinned、createdAt。"
        READ -> "result：Map，found、entry、text、uri、entryId、sourcePackage、sourceAppName、foregroundPackage、pinned、createdAt、updatedAt、items、count、totalCount、pinnedCount。"
        DELETE -> "result：Map，deletedCount、remainingCount。"
        DEDUPLICATE -> "result：Map，removedCount、remainingCount。"
        CLEAR -> "result：Map，status=SUBMITTED。"
        else -> "result：Map，entryId、text、type、pinned、createdAt、updatedAt、totalCount、updated / applied / deduplicated。"
    }

    fun label(key: String, value: String): String = labels[value] ?: SystemControls.label(key, value)
    private val labels = mapOf("BY_INDEX" to "按序号", "BY_ID" to "按 ID", "LATEST" to "最新一条", "SEARCH" to "搜索", "DEFAULT" to "置顶优先", "CHRONO" to "按时间", "PINNED" to "仅置顶", "UNPINNED" to "仅非置顶", "FOLLOW_SETTING" to "跟随设置", "DEDUPLICATE" to "合并重复", "ALWAYS_ADD" to "始终新增", "PASTE_AND_CLOSE" to "粘贴并关闭", "COPY_AND_CLOSE" to "复制并关闭", "PASTE_KEEP_OPEN" to "粘贴后保持打开", "COPY" to "仅复制", "PASTE" to "粘贴", "PIN" to "置顶", "UNPIN" to "取消置顶", "SOURCE" to "写入应用", "FOREGROUND" to "捕获时前台", "EITHER" to "任一应用", "RECENT" to "最近", "OLDER" to "早于", "SECONDS" to "秒", "MINUTES" to "分", "HOURS" to "小时", "MATCH_FIELDS" to "匹配属性", "EXISTS" to "存在", "NOT_EXISTS" to "不存在", "AT_LEAST_ONE" to "至少一条", "AT_LEAST_N" to "至少指定数量", "NONE" to "无匹配", "KEEP_LATEST" to "保留最新", "KEEP_PINNED_FIRST" to "优先保留置顶", "CLEAR_UNPINNED" to "清空非置顶", "CLEAR_ALL" to "全部删除", "MATCH" to "按筛选", "SECURE" to "防截屏", "APP" to "跟随应弦", "LIGHT" to "浅色", "DARK" to "深色", "TEXT" to "文字", "LINK" to "链接", "IMAGE" to "图片", "MIXED" to "混合", "ANY" to "不限")
}
