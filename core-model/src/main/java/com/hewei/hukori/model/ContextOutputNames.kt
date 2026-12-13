package com.hewei.hukori.model

/** Names belong to a producer. Values and the internal event schema are never converted. */
object ContextOutputNames {
    const val MIN_RUNTIME_VERSION = 22
    private val reserved = setOf("context", "hook", "hukori", "shortx", "console", "activity", "ui", "data", "input", "hw", "battery", "Packages", "importClass", "importPackage")
    fun checkName(name: String) {
        require(name.matches(Regex("[a-zA-Z_][a-zA-Z0-9_]{0,63}")) && name !in reserved && !name.startsWith("__hukori_")) { "上下文变量名称无效：$name" }
    }
    fun effective(original: String, overrides: Map<String, String>): String = overrides[original]?.takeIf(String::isNotBlank) ?: original
    fun <T> project(values: Map<String, T>, overrides: Map<String, String>): Map<String, T> {
        if(overrides.isEmpty()) return values
        return LinkedHashMap<String, T>().apply {
            values.forEach { (key, value) ->
                val target = effective(key, overrides)
                require(!containsKey(target)) { "上下文变量名称重复：$target" }
                put(target, value)
            }
        }
    }
    fun requiredBy(rule: RuleDefinition): Boolean = rule.triggerInstances().any { it.contextKeyOverrides.isNotEmpty() } ||
        DialogCapabilities.walk(rule.conditions + rule.actions).any { it.contextKeyOverrides.isNotEmpty() }

    fun validate(fragment: NodeFragment, definition: CapabilityDefinition? = null) {
        val overrides = fragment.trigger?.contextKeyOverrides ?: fragment.node!!.contextKeyOverrides
        require(overrides.size <= 128) { "上下文变量映射过多" }
        overrides.forEach { (original, target) -> checkName(original); checkName(target) }
        // An unresolved custom component is checked again after its pinned body is resolved.
        if(fragment.component != null && definition == null) return
        val raw = NodeContextRegistry.rawFields(fragment, definition)
        val editable = raw.filter { it.editor == ContextNameEditor.FIXED }.map { it.key }.toSet()
        require(overrides.keys.all { it in editable }) { "此字段不能在变量面板改名" }
        val names = NodeContextRegistry.fields(fragment, definition).map { it.key }
        require(names.distinct().size == names.size) { "上下文变量名称重复" }
    }

    fun validateRule(rule: RuleDefinition) { validateRuleAndCollectNodes(rule) }

    /** Return the complete validated walk for the remaining rule checks, without retaining it. */
    internal fun validateRuleAndCollectNodes(rule: RuleDefinition): List<ScriptNode> {
        rule.triggerInstances().forEach { validate(NodeFragment(CapabilityKind.TRIGGER, trigger=it)) }
        val nodes=DialogCapabilities.walk(rule.conditions + rule.actions)
        nodes.forEach { validate(NodeFragment(CapabilityKind.ACTION, node=it)) }
        rule.triggerInstances().filter { it.enabled && it.component == null }.groupBy { it.spec.provider }.values.forEach { group ->
            if(group.none { it.contextKeyOverrides.isNotEmpty() }) return@forEach
            val origins = HashMap<String, String>()
            group.forEach { trigger ->
                NodeContextRegistry.fields(NodeFragment(CapabilityKind.TRIGGER, trigger=trigger)).forEach { field ->
                    val source = trigger.spec.hook?.expressions?.find { it.contextKey == field.originalKey }?.let { "expression:${it.expressionMVEL}" } ?: field.originalKey
                    val previous = origins.putIfAbsent(field.key, source)
                    require(previous == null || previous == source) { "同次触发的上下文变量冲突：${field.key}" }
                }
            }
        }
        return nodes
    }

    fun rename(fragment: NodeFragment, field: ContextFieldDescriptor, input: String, definition: CapabilityDefinition? = null): NodeFragment {
        val name = input.trim()
        if(name.isNotEmpty()) checkName(name)
        val next = when(field.editor) {
            ContextNameEditor.PRIMARY -> fragment.copy(node=fragment.node!!.copy(outputKey=name))
            ContextNameEditor.SELECTION -> {
                val node = fragment.node!!
                val body = definition?.script ?: node
                val spec = DialogCapabilities.parse(if(node.component != null) body.copy(boundParameters=node.component.arguments) else body)
                val config = DialogCapabilities.config(spec.copy(selectionKey=name.ifBlank { "selectedItems" }))
                fragment.copy(node=if(node.component != null) node.copy(component=node.component.copy(arguments=node.component.arguments+config))
                    else node.copy(configuration=node.configuration+config, boundParameters=node.boundParameters-"spec"))
            }
            ContextNameEditor.FIXED -> {
                fun updated(old: Map<String, String>) = if(name.isBlank() || name == field.originalKey) old-field.originalKey else old+(field.originalKey to name)
                fragment.trigger?.let { fragment.copy(trigger=it.copy(contextKeyOverrides=updated(it.contextKeyOverrides))) }
                    ?: fragment.copy(node=fragment.node!!.copy(contextKeyOverrides=updated(fragment.node.contextKeyOverrides)))
            }
            ContextNameEditor.INLINE -> error("请在输入字段中修改变量名称")
        }
        validate(next, definition)
        return next
    }
}
