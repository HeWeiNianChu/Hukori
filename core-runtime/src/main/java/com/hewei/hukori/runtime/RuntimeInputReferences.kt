package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Read only the referenced cells, including live objects; never serialize a registry to resolve text. */
class RuntimeInputReferences(
    private val host: RuntimeHost,
    private val bindings: Map<String, Any?>,
    private val owner: String? = VariableInvocation.current()?.owner,
) : InputReferences.Source {
    private fun target(kind: InputReferences.Kind): Pair<VariableRegistry, VariableRegistry.Space>? {
        val registry = if(kind == InputReferences.Kind.LOCAL) bindings["__hukori_locals"] as? VariableRegistry else host.variables
        registry ?: return null
        val space = if(kind == InputReferences.Kind.PARAMETER) owner?.let(registry::space) ?: return null else registry.global
        return registry to space
    }
    override fun names(kind: InputReferences.Kind): Collection<String> = if(kind == InputReferences.Kind.CONTEXT) bindings.keys.filterNot { it.startsWith("__hukori_") }
        else (target(kind)?.let { (registry, space) -> ObservedCells.names(registry, space, bindings) }.orEmpty() + if(kind==InputReferences.Kind.PARAMETER)(bindings["__hukori_arguments"] as? Map<*,*>)?.keys?.filterIsInstance<String>().orEmpty() else emptyList()).distinct()
    override fun get(kind: InputReferences.Kind, name: String): InputReferences.Value? {
        if(kind == InputReferences.Kind.CONTEXT) return if(!name.startsWith("__hukori_") && name.substringBefore('.').substringBefore('[') !in setOf("shortx","hukori","console","context","hook")) ReferencePaths.binding(bindings,name)?.let { InputReferences.Value(it.value) } else null
        if(kind==InputReferences.Kind.PARAMETER)(bindings["__hukori_arguments"] as? Map<*,*>)?.let { if(it.containsKey(name))return InputReferences.Value(it[name]) }
        return target(kind)?.let { (registry, space) -> ObservedCells.cell(registry, space, name, bindings)?.let { InputReferences.Value(it.value) } }
    }
}
