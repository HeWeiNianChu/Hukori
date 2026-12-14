package com.hewei.hukori.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.UUID

@Serializable enum class CapabilityKind { TRIGGER, CONDITION, ACTION }
@Serializable enum class ParameterType { TEXT, INTEGER, DECIMAL, BOOLEAN, CHOICE, MULTI_CHOICE }
@Serializable data class ParameterField(val key: String, val label: String, val type: ParameterType = ParameterType.TEXT,
    val required: Boolean = false, val defaultValue: JsonElement = JsonNull, val choices: List<String> = emptyList(), val multiline: Boolean = false, val editorId: String = "", val editor: EditorMetadata = EditorMetadata())
@Serializable data class CapabilityRef(val id: String, val version: Int, val arguments: Map<String, JsonElement> = emptyMap()) {
    val key: String get() = "$id@$version"
}
@Serializable data class AuthenticationSpec(val methods: Set<String> = setOf("PASSWORD", "PIN", "PATTERN", "FINGERPRINT", "FACE"),
    val results: Set<String> = setOf("SUCCESS", "FAILURE"),
    val failureThreshold: Int? = null) {
    companion object {
        const val MAX_FAILURE_THRESHOLD = 1000
        const val COUNT_RUNTIME_VERSION = 71
        const val COUNT_SOURCE_METHOD = "lockscreenAuthenticationCounting"
    }
}
@Serializable data class CredentialChangeSpec(val changes: Set<String> = setOf("SET", "CHANGE", "REMOVE"))
@Serializable enum class BroadcastMode { RECEIVER, PRIVILEGED }
@Serializable data class BroadcastSpec(val actions: Set<String> = emptySet(), val senderPackage: String = "", val targetPackage: String = "",
    val extras: Map<String, String> = emptyMap(),
    // Missing on legacy rules: preserve their accepted-send semantics. New-node factories opt in.
    val mode: BroadcastMode = BroadcastMode.PRIVILEGED,
    val schemes: Set<String> = emptySet(), val categories: Set<String> = emptySet(),
    val receiverActions: List<String> = emptyList())
@Serializable data class SettingSpec(val namespace: String = "System", val key: String = "", val matchOld: Boolean = false,
    val oldValue: String? = null, val matchNew: Boolean = false, val newValue: String? = null)
/** Stable provider IDs are independent of the catalog and user-visible names. */
object SystemEventProfiles {
    val builds=mapOf(
        "OnePlus/yaap_guacamoleb/guacamoleb:16/BP4A.251205.006/eng.androi.20260522.192638:user/release-keys" to 36,
        "google/flame/flame:13/TQ3A.230805.001/1691673050:userdebug/release-keys" to 33,
    )
}
object Providers {
    const val HOOK = "hook.method"
    const val AUTHENTICATION = "system.authentication"
    const val CREDENTIAL = "system.credential"
    const val BROADCAST = "system.broadcast"
    const val SETTING = "system.setting"
    val triggers = setOf(HOOK, AUTHENTICATION, CREDENTIAL, BROADCAST, SETTING) + StateTriggers.ids + DeviceTriggers.ids + ScreenTriggers.ids + ApplicationTriggers.ids + TimeTriggers.ids + ScreenContent.WATCH + ScreenshotTriggers.ID + TelephonyTriggers.ids + KeyTriggers.ids + ExternalTriggers.ids + TouchIdleTriggers.ID + VariableTriggers.ID + NfcTriggers.ID + FileMediaTriggers.ids
    fun script(language: Language) = "script.${language.name.lowercase()}"
}
@Serializable data class TriggerSpec(val provider: String = Providers.HOOK, val hook: HookSpec? = null,
    val authentication: AuthenticationSpec = AuthenticationSpec(), val credential: CredentialChangeSpec = CredentialChangeSpec(),
    val broadcast: BroadcastSpec = BroadcastSpec(), val setting: SettingSpec = SettingSpec(),
    val configuration: Map<String,JsonElement> = emptyMap(), val textMatchers: Map<String,TextMatchSpec> = emptyMap())
@Serializable data class TriggerInstance(val id: String = UUID.randomUUID().toString(), val enabled: Boolean = true,
    val spec: TriggerSpec = TriggerSpec(hook = HookSpec()), val component: CapabilityRef? = null,
    val note: String = "", val tag: String = "", val contextKeyOverrides: Map<String, String> = emptyMap(), val editor: EditorMetadata = EditorMetadata())
@Serializable data class CapabilityDefinition(val id: String = UUID.randomUUID().toString(), val version: Int = 1,
    val kind: CapabilityKind = CapabilityKind.ACTION, val name: String = "新组件", val description: String = "",
    val category: String = "自定义", val keywords: List<String> = emptyList(), val icon: String = "code", val color: String = "blue",
    val parameters: List<ParameterField> = emptyList(), val outputs: String = "", val trigger: TriggerSpec? = null,
    val script: ScriptNode? = ScriptNode(), val createdAt: Long = System.currentTimeMillis(), val editor: EditorMetadata = EditorMetadata()) {
    val key: String get() = "$id@$version"
    val builtin: Boolean get() = id.startsWith("builtin.")
    fun card(archived: Boolean = false) = CapabilityCard(id, version, kind, name, description, category, keywords, icon, color, archived,trigger?.provider ?: script?.handlerId.orEmpty())
}
@Serializable data class CapabilityCard(val id: String, val version: Int, val kind: CapabilityKind, val name: String,
    val description: String = "", val category: String = "", val keywords: List<String> = emptyList(), val icon: String = "code",
    val color: String = "blue", val archived: Boolean = false, val provider: String = "") {
    val builtin get() = id.startsWith("builtin.")
}
@Serializable data class CapabilityQuery(val kind: CapabilityKind? = null, val text: String = "", val category: String = "",
    val origin: String = "ALL", val archived: Boolean = false, val limit: Int = 50, val cursor: String = "",
    val ids: Set<String>? = null)
@Serializable data class CapabilityPage(val items: List<CapabilityCard> = emptyList(), val next: String = "", val generation: Long = 0)
@Serializable data class CapabilityCursor(val generation: Long, val query: String, val position: String)
@Serializable data class CapabilityUsage(val ruleId: String, val ruleName: String, val instances: List<String>)
@Serializable data class TriggerEvent(val id: String = UUID.randomUUID().toString(), val provider: String, val userId: Int,
    val timestamp: Long = System.currentTimeMillis(), val capturedNanos: Long = System.nanoTime(),
    val values: Map<String, JsonElement> = emptyMap(), val triggerIds: List<String> = emptyList(), val truncated: Boolean = false, val triggerTags: List<String> = emptyList())

val ScriptNode.handlerId: String get() = provider.ifEmpty { Providers.script(language) }
fun RuleDefinition.triggerInstances(): List<TriggerInstance> = triggers ?: hook?.let {
    listOf(TriggerInstance(id = "legacy-hook", spec = TriggerSpec(hook = it)))
}.orEmpty()
val RuleDefinition.isCommand: Boolean get() = automatic?.not() ?: (triggers?.isEmpty() ?: (hook == null))
fun RuleDefinition.componentRefs(): List<CapabilityRef> = triggerInstances().mapNotNull { it.component } +
    DialogCapabilities.walk(conditions + actions).flatMap { listOfNotNull(it.component) + ControlCapabilities.allEvents(it).mapNotNull { event -> event.component } }

object CapabilityRules {
    private val keyPattern = Regex("[a-zA-Z_][a-zA-Z0-9_]{0,63}")
    /** Resolve a component's field defaults without validating its unfinished node draft. */
    fun editorBody(node: ScriptNode, definition: CapabilityDefinition): ScriptNode {
        val ref = requireNotNull(node.component)
        require(ref.id == definition.id && ref.version == definition.version) { "组件版本不符" }
        val body = requireNotNull(definition.script)
        return node.copy(language = body.language, source = body.source, provider = body.provider,
            configuration = SystemBars.instanceConfiguration(node, body),
            boundParameters = arguments(definition, InputReferences.normalize(body.provider, ref.arguments)))
    }
    fun arguments(definition: CapabilityDefinition, supplied: Map<String, JsonElement>, validateInputPatterns: Boolean = true): Map<String, JsonElement> {
        val provider = definition.script?.provider
        if (provider in InputActions.providers && definition.id == "builtin.$provider" &&
            definition.kind == CapabilityKind.ACTION && definition.parameters.isEmpty()) {
            // Built-in input forms store the native configuration schema in the reference.
            // They have no user-component parameter table; keep advanced/dormant fields
            // and validate with the same parser as native nodes, including deferred inputs.
            require(supplied.size <= 64 && supplied.keys.all(keyPattern::matches)) { "输入动作配置过大或字段无效" }
            InputActions.parse(requireNotNull(provider), supplied, deferred = true, validatePatterns = validateInputPatterns)
            return supplied.toMap()
        }
        require(supplied.keys.all { name -> definition.parameters.any { it.key == name } }) { "未知组件参数" }
        return definition.parameters.associate { p ->
            val value = supplied[p.key] ?: p.defaultValue
            require(!p.required || value != JsonNull && (value !is JsonPrimitive || value.content.isNotBlank())) { "必填参数：${p.label}" }
            if (value != JsonNull) require(when(p.type) {
                ParameterType.TEXT -> value is JsonPrimitive && value.isString
                ParameterType.INTEGER -> value is JsonPrimitive && !value.isString && value.longOrNull != null
                ParameterType.DECIMAL -> value is JsonPrimitive && !value.isString && value.doubleOrNull?.isFinite() == true
                ParameterType.BOOLEAN -> value is JsonPrimitive && !value.isString && value.booleanOrNull != null
                ParameterType.CHOICE -> value is JsonPrimitive && value.isString && value.content in p.choices
                ParameterType.MULTI_CHOICE -> value is JsonArray && value.all { it is JsonPrimitive && it.isString && it.content in p.choices }
            }) { "参数类型不符：${p.label}" }
            p.key to value
        }
    }
    fun validate(definition: CapabilityDefinition) = validate(definition, validateInputPatterns = true)
    fun validateForRuntime(definition: CapabilityDefinition) = validate(definition, validateInputPatterns = false)
    private fun validate(definition: CapabilityDefinition, validateInputPatterns: Boolean) {
        require(definition.id.matches(Regex("[a-zA-Z0-9_.-]{1,128}")) && definition.version > 0)
        require(definition.name.isNotBlank() && definition.name.length <= 128 && definition.description.length <= 8192)
        require(definition.category.length <= 64 && definition.keywords.size <= 64 && definition.keywords.all { it.length <= 128 })
        val maxIconLength = if (definition.icon.startsWith("data:image/")) 65560 else 128
        require(definition.icon.length <= maxIconLength && definition.color.length <= 32 && definition.outputs.length <= 8192)
        require(definition.parameters.size <= 32 && definition.parameters.map { it.key }.distinct().size == definition.parameters.size)
        definition.parameters.forEach { p ->
            require(keyPattern.matches(p.key) && p.label.length in 1..128 && p.choices.size <= 128 && p.choices.all{it.length<=256})
            if(p.defaultValue!=JsonNull) arguments(definition.copy(parameters=listOf(p.copy(required=false))),mapOf(p.key to p.defaultValue),validateInputPatterns)
        }
        require((definition.kind == CapabilityKind.TRIGGER) == (definition.trigger != null))
        if (definition.kind == CapabilityKind.TRIGGER) { require(definition.script == null); validateTrigger(requireNotNull(definition.trigger), template = true) }
        else { val node = requireNotNull(definition.script); require(node.component == null); Wire.validateRule(RuleDefinition(hook = null, conditions = if(definition.kind == CapabilityKind.CONDITION) listOf(node) else emptyList(), actions = if(definition.kind == CapabilityKind.ACTION) listOf(node) else emptyList()), template = true, validateInputPatterns = validateInputPatterns) }
        require(Wire.json.encodeToString(CapabilityDefinition.serializer(), definition).toByteArray().size <= 256 * 1024)
    }
    fun validateTrigger(spec: TriggerSpec, template: Boolean = false) {
        TriggerTextMatching.validate(spec, template)
        require(spec.provider.matches(Regex("[a-zA-Z0-9_.-]{1,128}"))) { "触发来源标识无效" }
        when(spec.provider) {
            Providers.HOOK -> requireNotNull(spec.hook).let { Wire.validateHook(it) }
            Providers.AUTHENTICATION -> {
                require(spec.authentication.methods.isNotEmpty() && spec.authentication.methods.all { it in AuthenticationSpec().methods })
                require(spec.authentication.results.isNotEmpty() && spec.authentication.results.all { it in AuthenticationSpec().results })
                require(spec.authentication.failureThreshold == null || spec.authentication.failureThreshold in 1..AuthenticationSpec.MAX_FAILURE_THRESHOLD) { "连续失败次数必须为 1–1000 的整数" }
            }
            Providers.CREDENTIAL -> require(spec.credential.changes.isNotEmpty() && spec.credential.changes.all { it in CredentialChangeSpec().changes })
            Providers.BROADCAST -> BroadcastTriggers.validate(spec, template)
            in ExternalTriggers.ids -> ExternalTriggers.validate(spec, template)
            in StateTriggers.ids -> StateTriggers.validate(spec, template)
            in DeviceTriggers.ids -> DeviceTriggers.validate(spec, template)
            in TelephonyTriggers.ids -> TelephonyTriggers.validate(spec, template)
            ScreenshotTriggers.ID -> ScreenshotTriggers.validate(spec, template)
            in FileMediaTriggers.ids -> FileMediaTriggers.validate(spec, template)
            in KeyTriggers.ids -> KeyTriggers.validate(spec, template)
            TouchIdleTriggers.ID -> TouchIdleTriggers.validate(spec, template)
            VariableTriggers.ID -> VariableTriggers.validate(spec, template)
            NfcTriggers.ID -> NfcTriggers.validate(spec, template)
            in ScreenTriggers.ids -> ScreenTriggers.validate(spec, template)
            in ApplicationTriggers.ids -> ApplicationTriggers.validate(spec, template)
            in TimeTriggers.ids -> TimeTriggers.validate(spec, template)
            ScreenContent.WATCH -> ScreenContent.validate(spec)
            Providers.SETTING -> require((template || spec.setting.namespace in setOf("System", "Secure", "Global")) && spec.setting.key.length in 1..256 && (spec.setting.oldValue?.length ?: 0)<=2048 && (spec.setting.newValue?.length ?: 0)<=2048)
        }
    }
    /** Only explicit whole-value placeholders are bound, never executable source. */
    fun bind(spec: TriggerSpec, arguments: Map<String, JsonElement>): TriggerSpec {
        fun replace(value: JsonElement): JsonElement = when(value) {
            is JsonObject -> JsonObject(value.mapValues { replace(it.value) })
            is JsonArray -> JsonArray(value.map(::replace))
            is JsonPrimitive -> if(value.isString && value.content.startsWith("{{") && value.content.endsWith("}}")) {
                arguments[value.content.substring(2, value.content.length - 2)] ?: error("未提供参数：${value.content}")
            } else value
            else -> value
        }
        return Wire.json.decodeFromJsonElement<TriggerSpec>(replace(Wire.json.encodeToJsonElement(spec))).also(::validateTrigger)
    }
    fun resolve(rule: RuleDefinition, lookup: (CapabilityRef) -> CapabilityDefinition): RuleDefinition =
        resolve(rule, validateInputPatterns = true, lookup = lookup)
    /** Only input selector regex is deferred; references, shape and other contracts remain checked. */
    fun resolveForRuntime(rule: RuleDefinition, lookup: (CapabilityRef) -> CapabilityDefinition): RuleDefinition =
        resolve(rule, validateInputPatterns = false, lookup = lookup)
    private fun resolve(rule: RuleDefinition, validateInputPatterns: Boolean, lookup: (CapabilityRef) -> CapabilityDefinition): RuleDefinition {
        fun definition(ref: CapabilityRef, kind: CapabilityKind) = lookup(ref).also {
            require(it.id == ref.id && it.version == ref.version && it.kind == kind) { "组件版本或类型不符：${ref.key}" }
            validate(it, validateInputPatterns)
        }
        fun trigger(t: TriggerInstance): TriggerInstance = t.component?.let { ref ->
            val d = definition(ref, CapabilityKind.TRIGGER)
            val body = requireNotNull(d.trigger); val args = arguments(d, ref.arguments, validateInputPatterns)
            t.copy(spec = InputReferences.normalize(if (body.provider in KeyTriggers.ids) KeyTriggers.bind(body, args) else bind(body, args)))
        } ?: t.copy(spec = InputReferences.normalize(t.spec))
        fun node(n: ScriptNode, kind: CapabilityKind, depth:Int=0): ScriptNode {
            require(depth<=16) { "动作嵌套超过 16 层" }
            val ref = n.component ?: return ControlCapabilities.mapEvents(NodeTree.mapChildren(InputReferences.normalize(n)) { child, role -> node(child, role,depth+1) }, ::trigger)
            val d = definition(ref, kind)
            val body = requireNotNull(d.script)
            return n.copy(language = body.language, source = body.source, provider=body.provider, configuration=SystemBars.instanceConfiguration(n, body), boundParameters = arguments(d, InputReferences.normalize(body.provider, ref.arguments), validateInputPatterns)).let(InputReferences::normalize).let { resolved ->
                ContextOutputNames.validate(NodeFragment(kind,node=resolved.copy(component=null)))
                val scoped=NodeTree.scopeChildren(ControlCapabilities.mapEvents(NodeTree.mapChildren(resolved) { child, role -> node(child, role,depth+1) }, ::trigger))
                if(scoped.component!=resolved.component) scoped.copy(boundParameters=arguments(d,InputReferences.normalize(body.provider,requireNotNull(scoped.component).arguments),validateInputPatterns)) else scoped
            }
        }
        val resolved=rule.copy(hook = null, triggers = rule.triggerInstances().map { t ->
            t.component?.let { ref -> val d = definition(ref, CapabilityKind.TRIGGER)
                val body=requireNotNull(d.trigger);val args=arguments(d,ref.arguments,validateInputPatterns)
                t.copy(spec = InputReferences.normalize(if(body.provider in KeyTriggers.ids)KeyTriggers.bind(body,args)else bind(body,args))) } ?: t.copy(spec = InputReferences.normalize(t.spec))
        }, conditions = rule.conditions.map { node(it, CapabilityKind.CONDITION) }, actions = rule.actions.map { node(it, CapabilityKind.ACTION) })
        // Resolve first, then validate per-instance names against the pinned producer contract.
        ContextOutputNames.validateRule(resolved.copy(triggers=resolved.triggerInstances().map{it.copy(component=null)}))
        return resolved
    }
    fun plain(value: JsonElement): Any? = when(value) {
        JsonNull -> null
        is JsonObject -> value.mapValues { plain(it.value) }
        is JsonArray -> value.map(::plain)
        is JsonPrimitive -> if(value.isString) value.content else value.booleanOrNull ?: value.longOrNull ?: value.doubleOrNull ?: value.content
    }
}

object BuiltinCapabilities {
    val definitions: List<CapabilityDefinition> by lazy {
        fun trigger(id: String, name: String, description: String, spec: TriggerSpec, words: List<String>, icon: String) =
            CapabilityDefinition(id = "builtin.trigger.$id", kind = CapabilityKind.TRIGGER, name = name, description = description,
                category = "系统事件", keywords = words, icon = icon, trigger = spec, script = null, createdAt = 0)
        buildList {
            addAll(DeviceCapabilities.definitions)
            addAll(ConnectivityCapabilities.definitions)
            addAll(SystemControls.definitions)
            addAll(ScreenContent.definitions)
            addAll(InputActions.definitions)
            add(KeyChordAction.definition)
            addAll(ScreenToolActions.definitions)
            addAll(GestureCapabilities.definitions)
            addAll(VariableCapabilities.definitions)
            add(VariableTriggers.definition)
            add(NfcTriggers.definition)
            add(TriggerTags.definition)
            addAll(ShortcutCapabilities.definitions)
            addAll(StateTriggers.definitions)
            addAll(DeviceTriggers.definitions)
            addAll(TelephonyTriggers.definitions)
            addAll(ScreenTriggers.definitions)
            add(TouchIdleTriggers.definition)
            addAll(ExternalTriggers.definitions)
            addAll(KeyTriggers.definitions)
            add(ScreenshotTriggers.definition)
            addAll(FileMediaTriggers.definitions)
            add(ScreenshotAction.definition)
            addAll(HukoriNetworkActions.builtins)
            addAll(ApplicationTriggers.definitions)
            addAll(TimeTriggers.definitions)
            add(ToastCapability.definition)
            add(SqlCapability.definition)
            addAll(DialogCapabilities.definitions)
            addAll(ApplicationSetCapabilities.definitions)
            addAll(FlowCapabilities.definitions)
            addAll(ExecutionDomains.definitions)
            addAll(ControlCapabilities.definitions)
            addAll(WallpaperAction.definitions)
            add(trigger("hook", "Method Hook", "在指定方法调用前或调用后触发", TriggerSpec(hook = HookSpec()), listOf("方法", "Hook"), "material:Code"))
            add(trigger("authentication", "锁屏身份验证结果", "选择验证方式及结果，可在连续失败达到指定次数时触发", TriggerSpec(Providers.AUTHENTICATION),
                listOf("密码输错", "密码正确", "PIN错误", "PIN正确", "图案错误", "图案正确", "指纹失败", "指纹成功", "面部失败", "面部成功", "解锁", "认证"), "material:Fingerprint"))
            add(trigger("credential", "锁屏凭据变更", "密码、PIN、图案的设置、修改或移除", TriggerSpec(Providers.CREDENTIAL), listOf("密码已更改", "锁屏密码", "PIN", "图案"), "material:Lock"))
            add(trigger("broadcast", "广播", "普通接收或高权限监听匹配的广播", BroadcastTriggers.newSpec(), listOf("广播", "Intent", "Action", "extras"), "material:CellTower"))
            add(trigger("setting", "系统设置项变更", "System、Secure、Global 设置值发生变化", TriggerSpec(Providers.SETTING, setting = SettingSpec(key = "screen_brightness")), listOf("设置项", "Settings", "值变化"), "material:Settings"))
            for(kind in listOf(CapabilityKind.ACTION, CapabilityKind.CONDITION)) for(language in Language.entries) {
                add(CapabilityDefinition(id = "builtin.${kind.name.lowercase()}.${language.name.lowercase()}", kind = kind,
                    name = when(language) { Language.JS -> "JavaScript"; Language.MVEL -> "MVEL 表达式"; Language.SHELL -> "Shell 命令" },
                    description = if(kind == CapabilityKind.CONDITION) "返回匹配结果" else "执行脚本", category = "脚本", keywords = listOf(language.name),
                    icon = if(language == Language.SHELL) "material:Terminal" else "material:Code",
                    script = ScriptNode(language = language, source = ""), createdAt = 0))
            }
        }
    }
    fun find(id: String, version: Int = 1): CapabilityDefinition? = definitions.firstOrNull { it.id == id && it.version == version } ?: LegacyScreenCapabilities.definitions.firstOrNull { it.id == id && it.version == version }
}
