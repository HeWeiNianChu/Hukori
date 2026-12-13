package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable data class ScreenPoint(val x: Int, val y: Int)
@Serializable data class ScreenRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int = (right - left).coerceAtLeast(0)
    val height: Int = (bottom - top).coerceAtLeast(0)
    val center: ScreenPoint = ScreenPoint(left + width / 2, top + height / 2)
    val topLeft = ScreenPoint(left, top)
    val topRight = ScreenPoint(right, top)
    val bottomLeft = ScreenPoint(left, bottom)
    val bottomRight = ScreenPoint(right, bottom)
    fun intersects(other: ScreenRect) = left < other.right && right > other.left && top < other.bottom && bottom > other.top
}
@Serializable data class ScreenWindow(
    val id: Int, val displayId: Int, val generation: Long, val packageName: String = "", val title: String? = null,
    val type: Int = 0, val layer: Int = 0, val active: Boolean = false, val focused: Boolean = false,
    val bounds: ScreenRect, val visibleRegions: List<ScreenRect> = listOf(bounds), val rotation: Int = 0,
)
@Serializable data class ScreenNode(
    val id: String, val windowId: Int, val windowGeneration: Long, val parentId: String? = null,
    val childIds: List<String> = emptyList(), val depth: Int = 0, val order: Int = 0,
    val packageName: String = "", val viewId: String? = null, val className: String? = null,
    val text: String? = null, val contentDescription: String? = null, val hintText: String? = null,
    val stateDescription: String? = null, val errorText: String? = null, val tooltipText: String? = null,
    val boundsInScreen: ScreenRect? = null, val boundsInParent: ScreenRect? = null, val boundsInWindow: ScreenRect? = null,
    val visibleRegions: List<ScreenRect> = emptyList(), val visible: Boolean = true, val enabled: Boolean = true,
    val clickable: Boolean = false, val longClickable: Boolean = false, val scrollable: Boolean = false,
    val editable: Boolean = false, val selected: Boolean = false, val checkable: Boolean = false, val checked: Boolean = false,
    val focusable: Boolean = false, val focused: Boolean = false, val accessibilityFocused: Boolean = false,
    val password: Boolean = false, val selectionStart: Int = -1, val selectionEnd: Int = -1,
    val actions: Map<String, String?> = emptyMap(), val collection: JsonObject? = null, val collectionItem: JsonObject? = null,
    val range: JsonObject? = null, val extras: JsonObject = JsonObject(emptyMap()),
    val source: String = "SYSTEM_NODE", val characterBounds: List<ScreenRect?>? = null,
) {
    val readableText: String get() = text?.takeIf(String::isNotBlank) ?: contentDescription?.takeIf(String::isNotBlank) ?: hintText.orEmpty()
    val key: String get() = "$windowId:$windowGeneration:$id"
}
@Serializable data class ScreenIssue(val code: String, val message: String, val windowId: Int? = null)
@Serializable data class ScreenSnapshot(
    val schemaVersion: Int = 1, val capturedAt: Long, val capturedNanos: Long, val durationNanos: Long,
    val userId: Int, val displayId: Int, val generation: Long, val windows: List<ScreenWindow>, val nodes: List<ScreenNode>,
    val complete: Boolean = true, val issues: List<ScreenIssue> = emptyList(), val source: String = "SYSTEM_NODE",
    val coverage: ScreenReadCoverage? = null,
) {
    val text: String = nodes.asSequence().map(ScreenNode::readableText).filter(String::isNotBlank).joinToString("\n")
    fun json(): JsonObject = Wire.json.encodeToJsonElement(serializer(), this).jsonObject
}
@Serializable enum class ScreenCaptureMode { POWER_SAVE, EVERY_CHANGE }
@Serializable enum class ScreenOccurrence {
    APPEARED, DISAPPEARED, CHANGED, APPEARED_OR_CHANGED;
    fun accepts(actual: ScreenOccurrence): Boolean = this == actual ||
        this == APPEARED_OR_CHANGED && (actual == APPEARED || actual == CHANGED)
}
@Serializable data class ScreenQuery(
    val displayId: Int = 0, val packages: Set<String> = emptySet(), val windowTypes: Set<Int> = emptySet(),
    val region: ScreenRect? = null, val text: TextMatchSpec = TextMatchSpec(), val viewId: String = "", val className: String = "",
    val includeDescriptions: Boolean = true, val characterBounds: Boolean = false, val enhancedPackages: Set<String> = emptySet(),
    val maxNodes: Int = 10000, val timeoutMs: Long = 3000, val eventMode: ScreenCaptureMode = ScreenCaptureMode.POWER_SAVE,
    val readScope: ScreenReadScope = ScreenReadScope(),
    val decisionOnly: Boolean = false, val projection: ScreenProjection = ScreenProjection.FULL,
    /** Internal, opt-in detached URLSpan metadata for the screen tools. */
    val toolTextMetadata: Boolean = false,
)
@Serializable data class ScreenMatch(val matched: Boolean, val known: Boolean, val nodes: List<ScreenNode>, val snapshot: ScreenSnapshot)
@Serializable data class ScreenWatchSpec(val query: ScreenQuery, val mode: ScreenCaptureMode = ScreenCaptureMode.POWER_SAVE,
    val occurrence: ScreenOccurrence = ScreenOccurrence.APPEARED, val fullSnapshot: Boolean = false)

object ScreenContent {
    const val READ = "system.screen.content.read"
    const val MATCH = "system.screen.content.match"
    const val WATCH = "system.screen.content.changed"
    const val SUBSCRIPTION_ERROR = "$WATCH.subscription"
    const val MIN_RUNTIME_VERSION = 20
    const val COMBINED_OCCURRENCE_RUNTIME_VERSION = 23
    const val SCOPED_READ_RUNTIME_VERSION = 36
    fun minimumRuntime(values: Map<String, JsonElement>): Int = if(text(values, "readMode", "ALL") != "ALL")
        SCOPED_READ_RUNTIME_VERSION else MIN_RUNTIME_VERSION
    fun minimumRuntime(spec: TriggerSpec): Int = maxOf(minimumRuntime(spec.configuration),
        if(text(spec.configuration, "occurrence") == ScreenOccurrence.APPEARED_OR_CHANGED.name) COMBINED_OCCURRENCE_RUNTIME_VERSION else MIN_RUNTIME_VERSION)
    val nodes = setOf(READ, MATCH)
    val providers = nodes + WATCH
    private val keys = setOf("displayId", "packages", "windowTypes", "region", "patterns", "textMode", "combination", "viewId", "className",
        "includeDescriptions", "characterBounds", "enhancedPackages", "maxNodes", "timeoutMs", "mode", "occurrence", "output",
        "readMode", "nodeStart", "nodeEnd", "nodeCount", "stopField", "stopValue", "stopTextMode", "stopOutput")
    fun text(values: Map<String, JsonElement>, key: String, default: String = "") = values[key]?.let {
        require(it is JsonPrimitive && it.isString) { "$key 需要文本" }; it.content
    } ?: default
    fun query(values: Map<String, JsonElement>): ScreenQuery {
        require(values.keys.all { it in keys }) { "未知屏幕内容参数" }
        fun value(key: String, default: String = "") = text(values, key, default)
        fun list(key: String) = value(key).lines().map(String::trim).filter(String::isNotEmpty).toSet()
        val area = value("region").takeIf(String::isNotBlank)?.split(',')?.map { it.trim().toInt() }?.let {
            require(it.size == 4 && it[2] > it[0] && it[3] > it[1]) { "区域应为左,上,右,下，且宽高为正" }
            ScreenRect(it[0], it[1], it[2], it[3])
        }
        val patterns = value("patterns").lines().filter(String::isNotEmpty)
        val mode = TextMatchMode.valueOf(value("textMode", "CONTAINS"))
        require(patterns.size <= 100 && patterns.all { it.length <= 4096 }) { "文本匹配项过多或过长" }
        if(mode in setOf(TextMatchMode.REGEX_CONTAINS, TextMatchMode.REGEX_FULL)) patterns.forEach { Regex(it) }
        val readMode = ScreenReadMode.valueOf(value("readMode", "ALL"))
        // Hidden branches stay in the draft, but only the selected branch is validated/executed.
        val readScope = when(readMode) {
            ScreenReadMode.ALL -> ScreenReadScope()
            ScreenReadMode.RANGE -> ScreenReadScope(readMode, value("nodeStart", "1").toInt(),
                value("nodeEnd", "200").toInt(), ScreenNodeCountMode.valueOf(value("nodeCount", "VISITED")))
            ScreenReadMode.UNTIL_TARGET -> ScreenReadScope(mode = readMode,
                targetField = ScreenTargetField.valueOf(value("stopField", "TEXT")), target = value("stopValue"),
                targetTextMode = TextMatchMode.valueOf(value("stopTextMode", "CONTAINS")),
                targetOutput = ScreenTargetOutput.valueOf(value("stopOutput", "TARGET")))
        }
        return ScreenQuery(value("displayId", "0").toInt(), list("packages"), list("windowTypes").map(String::toInt).toSet(), area,
            TextMatchSpec(patterns, mode, MatchCombination.valueOf(value("combination", "ANY"))), value("viewId"), value("className"),
            value("includeDescriptions", "true").toBooleanStrict(), value("characterBounds", "false").toBooleanStrict(), list("enhancedPackages"),
            value("maxNodes", "10000").toInt(), value("timeoutMs", "3000").toLong(),
            readScope = readScope).also {
            require(it.displayId >= 0 && it.maxNodes in 1..50000 && it.timeoutMs in 100..30000) { "显示屏、节点预算或读取期限无效" }
            require(it.packages.size <= 128 && it.enhancedPackages.size <= 128 && it.windowTypes.all { type -> type in 1..6 }) { "窗口或应用范围无效" }
            it.readScope.validate(it.maxNodes)
        }
    }
    fun captureScope(query: ScreenQuery) = query.copy(region = null, text = TextMatchSpec(), viewId = "", className = "",
        includeDescriptions = true, eventMode = ScreenCaptureMode.POWER_SAVE, readScope = ScreenReadScope(),
        decisionOnly = false, projection = ScreenProjection.FULL)
    fun configurationKey(values:Map<String,JsonElement>) = JsonObject(values.toSortedMap()).toString()
    fun watch(spec: TriggerSpec): ScreenWatchSpec = ScreenWatchSpec(query(spec.configuration),
        ScreenCaptureMode.valueOf(text(spec.configuration, "mode", "POWER_SAVE")),
        ScreenOccurrence.valueOf(text(spec.configuration, "occurrence", "APPEARED")),
        text(spec.configuration, "output", "MATCHES").also { require(it in setOf("MATCHES", "FULL")) } == "FULL")
    fun validate(spec: TriggerSpec) { require(spec.provider == WATCH); watch(spec) }
    fun validate(node: ScriptNode) { query(node.configuration + node.boundParameters); require(text(node.configuration + node.boundParameters, "output", "JSON") in setOf("JSON", "OBJECT", "TEXT")) }
    fun title(provider: String) = when(provider) { READ -> "提取屏幕内容"; MATCH -> "屏幕内容匹配"; else -> "屏幕内容出现或变化" }
    fun summary(spec: TriggerSpec): String = "${if(text(spec.configuration, "mode", "POWER_SAVE") == "POWER_SAVE") "省电优先" else "及时捕获"} / ${text(spec.configuration, "patterns").replace('\n', ' ').ifBlank { "符合筛选的内容" }}"
    val definitions by lazy { listOf(
        CapabilityDefinition(id = "builtin.$READ", name = title(READ), category = "屏幕", description = "读取可见窗口的文本、节点和坐标，支持完整 JSON", keywords = listOf("文本", "JSON", "节点", "坐标", "无障碍"), icon = "material:TextFields", script = ScriptNode(provider = READ), outputs = "result：JSON 字符串、结构化对象或文本，可自定义输出键", createdAt = 0),
        CapabilityDefinition(id = "builtin.$MATCH", kind = CapabilityKind.CONDITION, name = title(MATCH), category = "屏幕", description = "按文本、控件或区域匹配屏幕内容；读取不完整时不会误判不存在", keywords = listOf("文本", "包含", "节点", "屏幕"), icon = "material:Search", script = ScriptNode(provider = MATCH), outputs = "result：Boolean；读取不确定时报告不可用", createdAt = 0),
        // Persist creation defaults; omitted fields keep their legacy runtime behavior.
        CapabilityDefinition(id = "builtin.$WATCH", kind = CapabilityKind.TRIGGER, name = title(WATCH), category = "屏幕", description = "事件驱动，支持省电与及时捕获，输出命中详情或全屏快照", keywords = listOf("文本", "出现", "消失", "变化", "节点"), icon = "material:TextFields", script = null, trigger = TriggerSpec(provider = WATCH, configuration = mapOf(
            "mode" to JsonPrimitive(ScreenCaptureMode.EVERY_CHANGE.name),
            "occurrence" to JsonPrimitive(ScreenOccurrence.APPEARED_OR_CHANGED.name),
        )), outputs = "screen：命中快照；screenJson：JSON；matchedNodes：命中节点", createdAt = 0),
    ) }
}

/** Compiled once per rule, independent of Android node handles. */
class ScreenSelector(val query: ScreenQuery) {
    private val regexes = if(query.text.mode in setOf(TextMatchMode.REGEX_CONTAINS, TextMatchMode.REGEX_FULL)) query.text.patterns.map(::Regex) else emptyList()
    private fun eligible(n: ScreenNode, windows: Map<Int, ScreenWindow>): Boolean {
        val w = windows[n.windowId] ?: return false
        return n.visible && w.displayId == query.displayId && (query.packages.isEmpty() || n.packageName in query.packages) &&
            (query.windowTypes.isEmpty() || w.type in query.windowTypes) && (query.region == null || n.visibleRegions.ifEmpty { listOfNotNull(n.boundsInScreen) }.any { it.intersects(query.region) }) &&
            (query.viewId.isEmpty() || n.viewId == query.viewId || n.viewId?.substringAfter(":id/") == query.viewId) &&
            (query.className.isEmpty() || n.className == query.className)
    }
    internal fun pattern(index: Int, n: ScreenNode): Boolean {
        fun accepts(value: String?): Boolean = value != null && when(query.text.mode) {
            TextMatchMode.EXACT -> value == query.text.patterns[index]
            TextMatchMode.CONTAINS -> value.contains(query.text.patterns[index])
            TextMatchMode.REGEX_CONTAINS -> regexes[index].containsMatchIn(value)
            TextMatchMode.REGEX_FULL -> regexes[index].matches(value)
        }
        return accepts(n.text) || (n.text.isNullOrEmpty() && accepts(n.hintText)) ||
            (query.includeDescriptions && accepts(n.contentDescription))
    }
    internal fun matchesNode(n: ScreenNode, windows: Map<Int, ScreenWindow>): Boolean = eligible(n, windows) &&
        (query.text.patterns.isEmpty() || query.text.patterns.indices.any { pattern(it, n) })
    fun match(snapshot: ScreenSnapshot): ScreenMatch {
        val windows = snapshot.windows.associateBy { it.id }
        val targetOnly = query.readScope.mode == ScreenReadMode.UNTIL_TARGET && query.readScope.targetOutput == ScreenTargetOutput.TARGET
        val candidates = snapshot.nodes.filter { eligible(it, windows) && (!targetOnly || it.key == snapshot.coverage?.targetKey) }
        val matchedNodes = if(query.text.patterns.isEmpty()) candidates else candidates.filter { node -> query.text.patterns.indices.any { pattern(it,node) } }
        val matched = if(query.text.patterns.isEmpty()) candidates.isNotEmpty() else when(query.text.combination) {
            MatchCombination.ANY -> matchedNodes.isNotEmpty()
            MatchCombination.ALL -> query.text.patterns.indices.all { index -> candidates.any { pattern(index,it) } }
        }
        return ScreenMatch(matched, matched || snapshot.completeFor(query), if(matched) matchedNodes else emptyList(), snapshot)
    }
    fun select(snapshot: ScreenSnapshot): ScreenSnapshot {
        val result = match(snapshot)
        return snapshot.copy(nodes = result.nodes, windows = snapshot.windows.filter {it.displayId==query.displayId && (query.packages.isEmpty() || it.packageName in query.packages) && (query.windowTypes.isEmpty() || it.type in query.windowTypes)})
    }
}
