package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable enum class ScriptThread { Default, IO, UI }
@Serializable enum class ShellChannel { APP_PROXY, INJECTED, LEGACY_PROCESS }
@Serializable enum class VariableType { STRING, INT64, BOOLEAN, OBJECT, DICTIONARY }
@Serializable data class VariableValue(val scalar: String = "", val items: List<String>? = null,
    val type: VariableType = VariableType.STRING, val isSet: Boolean = true, val secret: Boolean = false, val dictionary: DictionaryValue? = null) {
    fun value(): Any = if(type == VariableType.DICTIONARY) if(isSet) DictionaryValues.decode(requireNotNull(dictionary))!! else "NO VALUE" else if(type == VariableType.OBJECT) if(isSet) "<对象实例>" else "未赋值 · 对象" else items ?: if(isSet) scalar else "NO VALUE"
    fun normalizedValue(value: String): String = when(type) {
        VariableType.STRING -> value
        VariableType.INT64 -> value.toLong().toString()
        VariableType.BOOLEAN -> value.toBoolean().toString()
        VariableType.OBJECT -> error("对象不能从文本转换")
        VariableType.DICTIONARY -> error("字典请使用专用接口")
    }
}
@Serializable data class RuntimePreferences(val scriptsEnabled: Boolean = true, val shellEnabled: Boolean = true,
    val customSu: String = "su --mount-master", val shellChannel: ShellChannel = ShellChannel.APP_PROXY,
    val jsAccelerationEnabled: Boolean = false)
@Serializable data class ListPreferences(val columns: Int = 2, val sort: String = "CREATED", val group: String = "全部", val flattened: Boolean = false, val reverse: Boolean = false, val enabledOnly: Boolean = false, val libraryVersion: Int = 3)
@Serializable enum class Language { JS, MVEL, SHELL }
@Serializable enum class Phase { BEFORE, AFTER }
@Serializable enum class HookMode { OBSERVE, MUTATE }
@Serializable data class HookExpression(val expressionMVEL:String="",val contextKey:String="",val editorId:String="",val editor:EditorMetadata=EditorMetadata())
@Serializable enum class ConditionMode { ALL, ANY }
@Serializable enum class RunStatus { RUNNING, SUCCESS, NOT_MATCHED, FAILED, CANCELLED, TIMED_OUT, UNAVAILABLE, SKIPPED }
@Serializable data class HookSpec(
    val packageName: String = "android",
    val processName: String = "system_server",
    val className: String = "com.android.server.power.PowerManagerService\$BinderService",
    val methodName: String = "isInteractive",
    val parameterTypes: List<String> = emptyList(),
    val returnType: String = "boolean",
    val phase: Phase = Phase.AFTER,
    val matchString: String = "",
    val mode:HookMode = HookMode.OBSERVE,
    val expressions:List<HookExpression> = emptyList(),
    val priority:Int = 0,
    val callbackBudgetMs:Long = 5,
)
@Serializable data class ScriptNode(
    val id: String = UUID.randomUUID().toString(),
    val language: Language = Language.JS,
    val source: String = "",
    val enabled: Boolean = true,
    val invert: Boolean = false,
    val timeoutMs: Long = 0,
    val thread: ScriptThread = ScriptThread.Default,
    val shellChannel: ShellChannel = ShellChannel.APP_PROXY,
    val singleShot: Boolean = false,
    val outputKey: String = "",
    val continueOnError: Boolean = false,
    val root: Boolean = false,
    val component: CapabilityRef? = null,
    val boundParameters: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    val provider: String = "",
    val configuration: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    val note: String = "",
    val contextKeyOverrides: Map<String, String> = emptyMap(),
    val editor: EditorMetadata = EditorMetadata(),
)
@Serializable data class RuleDefinition(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "新指令",
    val description: String = "",
    val icon: String = "code",
    val color: String = "blue",
    val group: String = "",
    val pinned: Boolean = false,
    val order: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val locals: Map<String, VariableValue> = emptyMap(),
    val parameters: Map<String, String> = emptyMap(),
    val enabled: Boolean = false,
    val hook: HookSpec? = HookSpec(),
    val conditionMode: ConditionMode = ConditionMode.ALL,
    val conditions: List<ScriptNode> = emptyList(),
    val actions: List<ScriptNode> = emptyList(),
    val triggers: List<TriggerInstance>? = null,
    val automatic: Boolean? = null,
    val createdAt: Long = order,
    val commandParameters: Map<String, VariableValue> = emptyMap(),
    val editor: EditorMetadata = EditorMetadata(),
)
@Serializable data class RuleSnapshot(val schemaVersion: Int = 2, val generation: Long = 0,
    val rules: List<RuleDefinition> = emptyList(), val runtime: RuntimePreferences = RuntimePreferences(),
    val globals: Map<String, VariableValue> = emptyMap())
@Serializable data class HookEvent(
    val ruleId: String, val generation: Long, val packageName: String,
    val processName: String, val method: String, val phase: Phase,
    val result: String? = null, val resultType: String = "null",
    val args: List<String?> = emptyList(), val argTypes: List<String> = emptyList(), val throwable: String? = null,
)
@Serializable data class SourceDiagnostic(val line: Int, val column: Int, val message: String, val warning: Boolean = false)
@Serializable data class StepRecord(val nodeId: String, val language: Language, val condition: Boolean,
    val status: RunStatus, val durationMs: Long, val output: Map<String, String> = emptyMap(), val error: String? = null, val executionThread: String = "", val channel: String = "",
    val sourceDigest: String = "", val diagnostic: SourceDiagnostic? = null,
    val executionDurationNs: Long? = null, val actualProcess: String = "", val actualUid: Int = -1,
    val componentId: String = "", val componentVersion: Int = 0, val branchPath: List<String> = emptyList())
@Serializable data class ExecutionRecord(val id: String = UUID.randomUUID().toString(), val ruleId: String,
    val ruleName: String, val startedAt: Long = System.currentTimeMillis(), val environment: String,
    val actualProcess: String = "", val uid: Int = -1, val logs: List<String> = emptyList(), val status: RunStatus = RunStatus.RUNNING, val steps: List<StepRecord> = emptyList(), val error: String? = null,
    val detailAvailable: Boolean = false, val runtimeDurationNs: Long? = null,
    val triggerEvent: TriggerEvent? = null, val queueDurationNs: Long? = null, val firstActionStartedAt: Long? = null)
@Serializable data class RuntimeState(val connected: Boolean = false, val api: Int = 0, val environment: String = "未连接",
    val generation: Long = 0, val hooks: Int = 0, val dropped: Long = 0, val errors: Map<String, String> = emptyMap(),
    val running: List<String> = emptyList(), val faulted: Boolean = false, val systemUiConnected: Boolean = false, val shellProxyConnected: Boolean = false, val injectedShellConnected: Boolean = false,
    val runtimeGeneration: Long = 0, val reloadState: String = "RUNNING", val reloadReason: String = "", val eventCounters: Map<String,Long> = emptyMap())
@Serializable data class ShellReply(val done: Boolean = false, val code: Int = 0, val out: String = "", val err: String = "", val truncated: Boolean = false, val error: String? = null, val launchProcess: String = "", val launchUid: Int = -1, val failure: RunStatus? = null, val executionDurationNs: Long? = null, val executionUid: Int = -1)
object Wire {
    val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    const val MAX_BYTES = 196608
    const val AUTHORITY = "com.hewei.hukori.bridge"
    fun decodeSnapshot(raw: String): RuleSnapshot {
        val parsed = json.parseToJsonElement(raw) as kotlinx.serialization.json.JsonObject
        val version = (parsed["schemaVersion"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 1
        val decoded = json.decodeFromString<RuleSnapshot>(raw)
        val value = decoded.copy(rules=decoded.rules.map(InputReferences::normalize))
        return if (version == 1) value.copy(schemaVersion = 2, rules = value.rules.map { rule ->
            fun legacy(node: ScriptNode) = node.copy(shellChannel = ShellChannel.LEGACY_PROCESS, singleShot = true)
            rule.copy(conditions = rule.conditions.map(::legacy), actions = rule.actions.map(::legacy))
        }) else value
    }
    /** Legacy owned-process/snapshot ABI only; system storage validates individual records. */
    fun validate(snapshot: RuleSnapshot) = validateSnapshot(snapshot, validateInputPatterns = true)
    /** Runtime boundaries must leave user input-regex compilation to the isolated worker. */
    fun validateForRuntime(snapshot: RuleSnapshot) = validateSnapshot(snapshot, validateInputPatterns = false)
    private fun validateSnapshot(snapshot: RuleSnapshot, validateInputPatterns: Boolean) {
        require(snapshot.schemaVersion in 1..2) { "不支持的配置版本" }
        require(snapshot.rules.size <= 100) { "最多 100 条规则" }
        require(snapshot.rules.map { it.id }.distinct().size == snapshot.rules.size) { "规则 ID 重复" }
        snapshot.rules.forEach { validateRule(it, template = false, validateInputPatterns = validateInputPatterns) }
        require(json.encodeToString(snapshot).toByteArray().size <= MAX_BYTES) { "配置超过传输限额" }
    }
    fun validateRule(rule: RuleDefinition) = validateRule(rule, template = false)
    fun validateRuleForRuntime(rule: RuleDefinition) = validateRule(rule, template = false, validateInputPatterns = false)
    /** Catalogue definitions may omit input values; runtime still enforces structure while deferring input regex. */
    internal fun validateRule(rule: RuleDefinition, template: Boolean, validateInputPatterns: Boolean = true) {
        rule.conditions.forEach { NodeTree.validateKind(it, CapabilityKind.CONDITION) }
        rule.actions.forEach { NodeTree.validateKind(it, CapabilityKind.ACTION) }
        val allNodes=ContextOutputNames.validateRuleAndCollectNodes(rule)
        rule.commandParameters.forEach { (name,value)->VariableValues.name(name);VariableValues.validate(value) }
        require(rule.id.isNotBlank() && rule.id.length <= 128) { "规则 ID 无效" }
            require(rule.name.isNotBlank()) { "请填写指令标题" }
            require(rule.name.length <= 128) { "指令标题最多 128 字" }
            require(rule.conditions.size + rule.actions.size <= 64) { "条件与动作总数最多 64 项" }
            require((rule.conditions + rule.actions).map { it.id }.let { ids -> ids.all { it.isNotBlank() } && ids.distinct().size == ids.size }) { "节点 ID 无效或重复" }
            require(allNodes.map { it.id }.distinct().size==allNodes.size) { "内嵌动作 ID 重复" }
            allNodes.forEach { node ->
                if (node.provider == WallpaperAction.PROVIDER && node.component == null) WallpaperAction.parse(node, deferred = true, template = node.configuration.isEmpty() && node.boundParameters.isEmpty())
                require(node.provider.isEmpty() || node.provider.matches(Regex("[a-zA-Z0-9_.-]{1,128}"))) { "能力来源标识无效" }
                require(node.provider !in Language.entries.map(Providers::script)) { "脚本节点必须使用语言字段，不能伪装为原生能力" }
                if(node.provider in ScreenContent.nodes && node.component == null) ScreenContent.validate(node)
                if(node.provider in ApplicationSetCapabilities.actions + ApplicationSetCapabilities.conditions && node.component == null) ApplicationSetCapabilities.validate(node,deferred=true,template=template)
                if(node.provider in GestureCapabilities.providers && node.component == null) GestureCapabilities.parse(node, deferred=true)
                if(node.provider in InputActions.providers && node.component == null) InputActions.parse(node, deferred=true, validatePatterns=validateInputPatterns)
                if(node.provider == KeyChordAction.PROVIDER && node.component == null) KeyChordAction.validate(KeyChordAction.parse(node), deferred=true)
                if(node.provider in ScreenToolActions.providers && node.component == null) ScreenToolActions.validate(ScreenToolActions.parse(node), deferred=true)
                if(node.provider in ShortcutCapabilities.providers && node.component==null)ShortcutCapabilities.validate(node, complete = !template)
                if(node.provider == TriggerTags.CONDITION && node.component == null) TriggerTags.validate(node, complete = !template)
                if(node.provider in HukoriNetworkActions.providers && node.component == null && (node.configuration.isNotEmpty() || node.boundParameters.isNotEmpty())) HukoriNetworkActions.validate(node)
                if(node.provider == ScreenshotAction.PROVIDER && node.component == null) ScreenshotAction.validate(ScreenshotAction.parse(node), deferred = true)
                if(node.provider in SystemControls.providers && node.component == null) SystemControls.parse(node, deferred = true, template = node.configuration.isEmpty() && node.boundParameters.isEmpty())
                if(node.provider in ConnectivityCapabilities.providers && node.component == null) ConnectivityCapabilities.parse(node, deferred = true)
                if(node.provider == SqlCapability.PROVIDER && node.component == null) SqlCapability.validate(node, template=node.configuration.isEmpty() && node.boundParameters.isEmpty())
                require(node.note.length <= 8192) { "备注过长" }
                require(node.source.length <= 32768) { "脚本代码不能超过 32768 字符" }
                require(node.timeoutMs == 0L || node.timeoutMs in 50..3600000) { "节点超时时间需为 0（不限）或 50–3600000 毫秒" }
                require(node.outputKey.isEmpty() || node.outputKey.matches(Regex("[a-zA-Z_][a-zA-Z0-9_]*"))) { "输出变量名需以字母或下划线开头，且仅包含字母、数字和下划线" }
                require(node.language != Language.SHELL || node.outputKey !in setOf("shellCode", "shellErr", "shellTruncated")) { "输出变量不能覆盖 Shell 状态字段" }
                require(node.outputKey !in setOf("context", "hook", "hukori", "shortx", "console", "activity", "ui", "data", "input", "hw", "battery", "Packages", "importClass", "importPackage")) { "输出变量名「${node.outputKey}」为系统保留字，请更换其他名称" }
            }
            require(!rule.enabled || rule.isCommand || rule.triggerInstances().any { it.enabled }) { "自动指令需要至少一个启用的触发器" }
            require(rule.triggerInstances().size <= 32) { "最多 32 个触发器" }
            require(rule.triggerInstances().map { it.id }.distinct().size == rule.triggerInstances().size) { "触发器 ID 重复" }
            rule.triggerInstances().forEach { require(it.note.length <= 8192 && it.tag.length <= 128) { "触发器备注或标签过长" }; if(it.component == null) CapabilityRules.validateTrigger(it.spec) }
            (rule.triggerInstances().mapNotNull { it.component } + allNodes.flatMap { node -> listOfNotNull(node.component) + ControlCapabilities.allEvents(node).mapNotNull { event -> event.component } }).forEach {
                val budget = when(it.id) {
                    "builtin.${DeviceInteractions.WRITE}" -> DeviceInteractions.MAX_IMAGE_TEXT + 65536
                    "builtin.action.${ControlCapabilities.WAIT}" -> 2 * 1024 * 1024
                    else -> 32768
                }
                val maxArgs = if(it.id in InputActions.providers.map { provider -> "builtin.$provider" }) 64 else 32
                require(it.id.matches(Regex("[a-zA-Z0-9_.-]{1,128}")) && it.version > 0) { "组件引用标识或版本无效" }
                require(it.arguments.size <= maxArgs) { "组件参数数量超出上限（最多 $maxArgs 项）" }
                require(it.arguments.values.sumOf { value -> value.toString().length } <= budget) { "组件参数内容体积超出上限" }
            }
        }
    fun validateHook(it: HookSpec) {
                require(it.packageName.isNotBlank()) { "请填写目标包名" }
                require(it.processName.isNotBlank()) { "请填写目标进程名" }
                require(it.className.isNotBlank()) { "请填写目标类名" }
                require(it.methodName.isNotBlank()) { "请填写目标方法名" }
                require(it.parameterTypes.size<=128&&it.parameterTypes.all{type->type.length in 1..512}) { "方法参数类型最多 128 项，且每项长度需在 1–512 字符以内" }
                require(it.expressions.size<=32 && it.expressions.sumOf{e->e.expressionMVEL.length}<=32768) { "同步表达式最多 32 项且总长度不能超过 32768 字符" }
                require(it.expressions.all{e->e.contextKey.length<=128}) { "同步表达式输出变量名最多 128 字" }
                require(it.callbackBudgetMs in 0..1000) { "超限熔断阈值需在 0–1000 毫秒之间" }
                require(it.mode==HookMode.MUTATE || it.expressions.isEmpty()){"同步表达式需要显式启用方法修改"}
    }
}
object Samples {
    fun command() = RuleDefinition(id = "hukori-sample-chain", name = "三种语言 · 初次运行", enabled = true, hook = null, conditions = emptyList(),
        actions = listOf(
            ScriptNode(id = "sample-js", source = "var sampleValue = 1 + 2;\nsampleValue;", timeoutMs = 5000),
            ScriptNode(id = "sample-mvel", language = Language.MVEL, source = "Integer.parseInt(jsRet) + 1", timeoutMs = 5000),
            ScriptNode(id = "sample-shell", language = Language.SHELL, source = "printf 'hukori-ok'", timeoutMs = 5000)))
    fun screen() = RuleDefinition(id = "hukori-screen-query", name = "屏幕交互状态", enabled = false,
        actions = listOf(ScriptNode(source = "var screenState = hook.result;\n'屏幕交互状态：' + screenState;", timeoutMs = 5000)))
}
