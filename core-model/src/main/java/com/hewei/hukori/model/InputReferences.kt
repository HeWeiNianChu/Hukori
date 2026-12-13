package com.hewei.hukori.model

import kotlinx.serialization.json.*

/** One pass over the original input. Values are never interpreted as expressions or new tokens. */
object InputReferences {
    const val MIN_RUNTIME_VERSION = 17
    enum class Kind(val prefix: String) { CONTEXT(""), GLOBAL("globalVarOf$"), PARAMETER("argOf$"), LOCAL("localVarOf$") }
    data class Value(val value: Any?)
    data class Result(val value: Any?, val wholeReference: Boolean = false)
    interface Source {
        fun names(kind: Kind): Collection<String>
        fun get(kind: Kind, name: String): Value?
    }
    private val contextToken = Regex("\\{([^{}\\r\\n]+)\\}")
    fun mayReference(text: String) = Kind.entries.drop(1).any { it.prefix in text } || contextToken.containsMatchIn(text)
    /** Validation may defer for tokens, but JSON object syntax and regex counts are literals. */
    fun mayDeferValidation(text: String): Boolean = Kind.entries.drop(1).any { it.prefix in text } ||
        contextToken.findAll(text).any { match ->
            val key = match.groupValues[1]
            (match.range.first == 0 || text[match.range.first - 1] != '{') &&
                (match.range.last + 1 == text.length || text[match.range.last + 1] != '}') &&
                '"' !in key  && !key.matches(Regex("[0-9]+(?:,[0-9]*)?"))
        }
    private fun namePart(c: Char) = c.isLetterOrDigit() || c in "_.-"
    fun resolve(text: String, source: Source): Result {
        if (!mayReference(text)) return Result(text)
        val names = mutableMapOf<Kind, List<String>>()
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            var end = i
            var found: Value? = null
            if (text[i] == '{' && (i == 0 || text[i - 1] != '{')) {
                val match = contextToken.matchAt(text, i)
                if (match != null && (match.range.last + 1 == text.length || text[match.range.last + 1] != '}')) {
                    end = match.range.last + 1
                    found = source.get(Kind.CONTEXT, match.groupValues[1])
                }
            } else for (kind in Kind.entries.drop(1)) {
                if (!text.startsWith(kind.prefix, i)) continue
                val start = i + kind.prefix.length
                val name = names.getOrPut(kind) { source.names(kind).sortedByDescending(String::length) }.firstOrNull {
                    text.startsWith(it, start) && (start + it.length == text.length || !namePart(text[start + it.length]) || Kind.entries.drop(1).any { kind -> text.startsWith(kind.prefix,start+it.length) })
                }
                if (name != null) { end = start + name.length; found = source.get(kind, name) }
                else {
                    end = start
                    while(end < text.length && namePart(text[end]) &&
                        (end == start || Kind.entries.drop(1).none { text.startsWith(it.prefix,end) })) end++
                }
                break
            }
            if (found != null) {
                if (i == 0 && end == text.length) return Result(found.value, true)
                out.append(render(found.value)); i = end
            } else if (end > i) { out.append(text, i, end); i = end }
            else { out.append(text[i]); i++ }
        }
        return Result(out.toString())
    }
    fun dependencies(text:String,source:Source):Set<Pair<Kind,String>> {
        val found=linkedSetOf<Pair<Kind,String>>()
        resolve(text,object:Source {
            override fun names(kind:Kind)=source.names(kind)
            override fun get(kind:Kind,name:String):Value? { found+=kind to name;return source.get(kind,name) }
        })
        return found
    }
    /** Uses the resolver's token boundaries, and also observes names which do not exist yet. */
    fun observedDependencies(text: String, source: Source): Set<Pair<Kind, String>> {
        val candidates = mutableMapOf<Kind, Collection<String>>()
        fun candidateNames(kind: Kind): Collection<String> = candidates.getOrPut(kind) {
            val names = linkedSetOf<String>()
            var offset = text.indexOf(kind.prefix)
            while (offset >= 0) {
                val start = offset + kind.prefix.length
                var end = start
                while (end < text.length && namePart(text[end]) &&
                    (end == start || Kind.entries.drop(1).none { text.startsWith(it.prefix, end) })) end++
                if (end > start) names += text.substring(start, end)
                offset = text.indexOf(kind.prefix, start)
            }
            source.names(kind) + names
        }
        val found = linkedSetOf<Pair<Kind, String>>()
        resolve(text, object : Source {
            override fun names(kind: Kind) = candidateNames(kind)
            override fun get(kind: Kind, name: String): Value {
                found += kind to name
                return Value(null)
            }
        })
        return found
    }
    fun render(value: Any?): String = when(value) {
        null -> ""
        is String -> value
        is JsonElement -> if(value is JsonPrimitive) value.contentOrNull.orEmpty() else value.toString()
        is Map<*, *>, is Iterable<*>, is Array<*> -> jsonValue(value).toString()
        else -> value.toString()
    }
    private fun jsonValue(value: Any?): JsonElement {
        val visiting = java.util.IdentityHashMap<Any,Boolean>()
        var count=0
        fun encode(current:Any?,depth:Int):JsonElement {
            require(depth<=32 && ++count<=100_000){"引用内容超过大小或深度限制"}
            return when(current) {
                null -> JsonNull
                is JsonElement -> current
                is Boolean -> JsonPrimitive(current)
                is Number -> JsonPrimitive(current)
                is Map<*, *>, is Iterable<*>, is Array<*> -> {
                    require(visiting.put(current,true)==null){"引用内容不能包含循环结构"}
                    try { when(current) {
                        is Map<*, *> -> JsonObject(current.entries.associate{it.key.toString() to encode(it.value,depth+1)})
                        is Iterable<*> -> JsonArray(current.map{encode(it,depth+1)})
                        is Array<*> -> JsonArray(current.map{encode(it,depth+1)})
                        else -> error("不可达")
                    } } finally { visiting.remove(current) }
                }
                else -> JsonPrimitive(current.toString())
            }
        }
        return encode(value,0)
    }
    fun variableProvider(provider: String) = provider.startsWith("variable.") || provider.startsWith("dictionary.")
    /** Old persisted selectors are accepted at the boundary, never exposed or emitted again. */
    fun normalize(provider: String, values: Map<String, JsonElement>): Map<String, JsonElement> {
        if (!variableProvider(provider) || "source" !in values) return values
        val next = values - "source"
        return if ((values["source"] as? JsonPrimitive)?.content == "context") {
            val key = (values["value"] as? JsonPrimitive)?.content.orEmpty()
            next + ("value" to JsonPrimitive("{$key}"))
        } else next
    }
    fun normalize(node: ScriptNode): ScriptNode = node.copy(
        configuration = normalize(node.provider, node.configuration),
        boundParameters = normalize(node.provider, node.boundParameters),
        component = node.component?.let { it.copy(arguments = normalize(it.id.removePrefix("builtin."), it.arguments)) },
    ).let(SystemBars::normalize)
    fun normalize(spec: TriggerSpec): TriggerSpec = TriggerTextMatching.fields(spec.provider).fold(spec) { next, field ->
        val match = TriggerTextMatching.effective(next, field.key)
        if (field.key !in next.textMatchers && match.patterns.any(::mayDeferValidation)) TriggerTextMatching.withMatch(next, field.key, match) else next
    }
    fun normalize(rule: RuleDefinition) = rule.copy(
        triggers = rule.triggers?.map { it.copy(spec = normalize(it.spec)) },
        conditions = rule.conditions.map { NodeTree.map(it,transform=::normalize) }, actions = rule.actions.map { NodeTree.map(it,transform=::normalize) })

    /** Inspect effective component arguments too; a loaded older module must never misread a token. */
    fun requiredBy(rule: RuleDefinition, lookup: (CapabilityRef) -> CapabilityDefinition): Boolean {
        val resolved = CapabilityRules.resolve(normalize(rule), lookup)
        val declared = resolved.triggerInstances().flatMap { it.spec.hook?.expressions.orEmpty() }.map { it.contextKey }
        fun dynamicText(text: String) = mayDeferValidation(text) || declared.any { it.isNotEmpty() && "{$it}" in text }
        fun dynamic(value: JsonElement?) = value is JsonPrimitive && value.isString && dynamicText(value.content)
        return (resolved.conditions + resolved.actions).any { node ->
            node.boundParameters.values.any(::dynamic) || variableProvider(node.provider) && dynamic(node.configuration["value"])
        } || resolved.triggerInstances().any { trigger ->
            TriggerTextMatching.fields(trigger.spec.provider).any { field ->
                TriggerTextMatching.effective(trigger.spec, field.key).patterns.any(::dynamicText)
            }
        }
    }
    fun icon(operation: String) = "material:" + when(operation) {
        "create" -> "AddCircle"; "set", "setEntry" -> "Save"; "update" -> "Edit"
        "clear" -> "Backspace"; "delete", "deleteEntry" -> "Delete"; "read", "get", "getEntry" -> "ContentCopy"
        "names", "listKeys" -> "List"; "describe", "size" -> "Info"; else -> "CompareArrows"
    }
}
