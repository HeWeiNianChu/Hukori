package com.hewei.hukori.model

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Registration and send observation are different event stages, never fallback alternatives. */
object BroadcastTriggers {
    const val MIN_RUNTIME_VERSION = 70
    fun newSpec() = TriggerSpec(Providers.BROADCAST, broadcast = BroadcastSpec(mode = BroadcastMode.RECEIVER))
    private const val RECEIVER_SOURCE = "${Providers.BROADCAST}:RECEIVER"
    private const val PRIVILEGED_SOURCE = "${Providers.BROADCAST}:PRIVILEGED"
    fun sourceKey(mode: BroadcastMode) = when (mode) {
        BroadcastMode.RECEIVER -> RECEIVER_SOURCE
        BroadcastMode.PRIVILEGED -> PRIVILEGED_SOURCE
    }
    fun sourceKey(event: TriggerEvent): String =
        if (event.provider == Providers.BROADCAST) sourceKey(eventMode(event)) else event.provider
    fun eventMode(event: TriggerEvent): BroadcastMode =
        (event.values["broadcastMode"] as? JsonPrimitive)?.contentOrNull?.let { value ->
            BroadcastMode.entries.find { it.name == value }
        } ?: BroadcastMode.PRIVILEGED

    fun validate(spec: TriggerSpec, template: Boolean = false) {
        val broadcast = spec.broadcast
        require(broadcast.actions.size <= 32 && broadcast.actions.all { it.isNotBlank() && it.length <= 256 }) { "广播 Action 最多 32 条，每条最多 256 字符" }
        require(broadcast.extras.size <= 32 && broadcast.extras.all { it.key.length in 1..128 && it.value.length <= 2048 }) { "广播 Extras 超出输入限制" }
        // Retain inactive drafts with bounded input; only the selected mode's semantics can block saving.
        require(broadcast.receiverActions.size <= 32 && broadcast.receiverActions.all { it.length <= 256 }) { "普通广播 Action 超出输入限制" }
        require(broadcast.schemes.size <= 16 && broadcast.schemes.all { it.length <= 64 }) { "URI scheme 超出输入限制" }
        require(broadcast.categories.size <= 32 && broadcast.categories.all { it.length <= 256 }) { "广播 Category 超出输入限制" }
        if (broadcast.mode != BroadcastMode.RECEIVER) return
        require(broadcast.schemes.all { it.matches(Regex("[A-Za-z][A-Za-z0-9+.-]{0,63}")) }) { "URI scheme 无效" }
        require(broadcast.categories.all { it.isNotBlank() && !InputReferences.mayDeferValidation(it) }) { "广播 Category 必须为固定文本" }
        val match = TriggerTextMatching.effective(spec, "action")
        require(match.mode == TextMatchMode.EXACT && match.combination == MatchCombination.ANY) { "普通接收需要精确 Action 列表，任意一条匹配" }
        require((template || match.patterns.any(String::isNotBlank)) && match.patterns.size <= 32 && match.patterns.all { it.length <= 256 }) { "普通接收需要 1–32 条非空 Action" }
        require(match.patterns.all { value ->
            !InputReferences.mayDeferValidation(value.replace(Regex("argOf\\$[\\p{L}\\p{N}_.-]+"), "parameter")) || template && "{{" in value
        }) { "普通接收的 Action 只支持固定文本或准备时可解析的指令参数；动态匹配请选择高权限监听" }
    }

    /** Resolve only immutable rule parameters. Event/global/local references remain dynamic. */
    fun preparedAction(spec: TriggerSpec, rule: RuleDefinition, parameters: InputReferences.Source? = null): TextMatchSpec {
        val match = TriggerTextMatching.effective(spec, "action")
        if (spec.broadcast.mode != BroadcastMode.RECEIVER) return match
        val source = object : InputReferences.Source {
            override fun names(kind: InputReferences.Kind) =
                if (kind == InputReferences.Kind.PARAMETER) parameters?.names(kind) ?: (rule.parameters.keys + rule.commandParameters.keys) else emptySet()
            override fun get(kind: InputReferences.Kind, name: String): InputReferences.Value? =
                if (kind == InputReferences.Kind.PARAMETER) parameters?.get(kind, name) ?: rule.commandParameters[name]?.let { InputReferences.Value(it.value()) }
                    ?: rule.parameters[name]?.let { InputReferences.Value(it) } else null
        }
        return match.copy(patterns = match.patterns.map { value ->
            val dependencies = InputReferences.observedDependencies(value, source)
            if (dependencies.isNotEmpty() && dependencies.all { (kind, name) -> kind == InputReferences.Kind.PARAMETER && source.get(kind, name) != null })
                InputReferences.render(InputReferences.resolve(value, source).value) else value
        })
    }

    /** null means dynamic/wildcard; empty means a provably impossible exact ALL match. */
    fun exactActions(match: TextMatchSpec): Set<String>? {
        val values = match.patterns.filter(String::isNotBlank)
        if (values.isEmpty() || match.mode != TextMatchMode.EXACT || values.any(InputReferences::mayDeferValidation)) return null
        val actions = values.toSet()
        return if (match.combination == MatchCombination.ALL && actions.size > 1) emptySet() else actions
    }
    fun needsSender(spec: TriggerSpec) = TriggerTextMatching.effective(spec, "senderPackage").patterns.any(String::isNotBlank)
}
