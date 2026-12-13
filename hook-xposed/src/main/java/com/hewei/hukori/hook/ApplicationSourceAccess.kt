package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/** Only prepared members are visible to event callbacks; no DEX, disk or reflective discovery there. */
internal class ApplicationSourceAccess(
    private val loader: ClassLoader,
    private val contracts: Map<String, ApplicationSourceContracts.Group> = ApplicationSourceContracts.groups,
    private val resolve: (Collection<SystemMethodDescriptor>) -> Map<SystemMethodDescriptor, Result<Method>> = { SystemSourceMethods(loader).prepare(it) },
) : AutoCloseable {
    private data class Plan(val layout: String, val methods: Map<String, SystemMethodDescriptor>,
        val fields: List<Pair<ApplicationSourceContracts.Field, Field>>)
    private data class Prepared(val layout: String, val methods: Map<String, Method>)
    private fun interface Reader { fun read(receiver: Any): Any? }
    private val groups = ConcurrentHashMap<String, Result<Prepared>>()
    private val fields = ConcurrentHashMap<Pair<Class<*>, String>, Field>()
    private val calls = ConcurrentHashMap<Pair<Class<*>, String>, Reader>()
    fun type(name: String): Class<*> = when (name) {
        "int" -> Int::class.javaPrimitiveType!!; "boolean" -> Boolean::class.javaPrimitiveType!!
        "long" -> Long::class.javaPrimitiveType!!; "void" -> Void.TYPE
        else -> if (name.endsWith("[]")) java.lang.reflect.Array.newInstance(type(name.dropLast(2)), 0).javaClass
            else Class.forName(name, false, loader)
    }
    private fun exists(spec: SystemMethodDescriptor): Boolean = try {
        val method = type(spec.owner).getDeclaredMethod(spec.name, *spec.parameters.map(::type).toTypedArray())
        method.returnType == type(spec.result) && !Modifier.isAbstract(method.modifiers)
    } catch (_: ClassNotFoundException) { false } catch (_: NoSuchMethodException) { false }

    private fun findField(spec: ApplicationSourceContracts.Field): Field? {
        var cls: Class<*>? = try { type(spec.owner) } catch (_: ClassNotFoundException) { return null }
        while (cls != null) {
            try { return cls.getDeclaredField(spec.name) } catch (_: NoSuchFieldException) { cls = cls.superclass }
        }
        return null
    }

    private fun plan(spec: ApplicationSourceContracts.Group): Plan {
        check(spec.absentMethods.none(::exists) && spec.absentFields.none { findField(it) != null }) { "layout_not_applicable：${spec.layout}" }
        return Plan(spec.layout, spec.methods.associate { it.role to it.select(::exists) }, spec.fields.map { f ->
            f to checkNotNull(findField(f)) { "field_missing：${f.owner}#${f.name}" }.apply {
                check(SystemSourceMethods.typeName(type) in f.types) { "field_mismatch：${f.owner}#${f.name}" }
                isAccessible = true
            }
        })
    }

    fun prepare(requested: Set<String>) {
        // Successful prepared members belong to this loader/session and remain valid until close.
        // An explicit configuration update may retry a failed preparation, never a callback.
        val plans = requested.filter { groups[it]?.isSuccess != true }.associateWith { id -> runCatching {
            val candidates = contracts.getValue(id).layouts().map { runCatching { plan(it) } }
            val found = candidates.mapNotNull { it.getOrNull() }
            check(found.size == 1) { if(found.isEmpty()) "source_layout_missing：$id：" +
                candidates.joinToString("；") { it.exceptionOrNull()?.message.orEmpty() }.take(2048)
                else "ambiguous_source_layout：$id：${found.joinToString { it.layout }}" }
            found.single()
        } }
        val all = plans.values.mapNotNull { it.getOrNull() }.flatMap { it.methods.values }.distinct()
        val resolved = if (all.isEmpty()) emptyMap() else resolve(all)
        plans.forEach { (id, result) -> groups[id] = result.mapCatching { plan ->
            val members = plan.methods.mapValues { resolved.getValue(it.value).getOrThrow() }
            plan.fields.forEach { (spec, field) ->
                fields[field.declaringClass to spec.role] = field
                calls[field.declaringClass to spec.role] = Reader(field::get)
            }
            members.filterValues { it.parameterCount == 0 }.forEach { (role, method) ->
                val reader = Reader { receiver -> method.invoke(receiver) }
                calls[method.declaringClass to role] = reader
                calls[method.declaringClass to method.name] = reader
            }
            Prepared(plan.layout, members)
        } }
    }
    fun requireReady(group: String) { groups.getValue(group).getOrThrow() }
    fun layout(group: String): String = groups.getValue(group).getOrThrow().layout
    fun hasMethod(group: String, role: String): Boolean = groups.getValue(group).getOrThrow().methods.containsKey(role)
    fun method(group: String, role: String): Method = groups.getValue(group).getOrThrow().methods.getValue(role)
    fun field(owner: String, role: String): Field = prepared(fields, type(owner), role)
    fun get(receiver: Any, name: String): Any? = prepared(fields, receiver.javaClass, name).get(receiver)
    fun call(receiver: Any, name: String): Any? = prepared(calls, receiver.javaClass, name).read(receiver)
    private fun <T : Any> prepared(cache: ConcurrentHashMap<Pair<Class<*>,String>,T>, type: Class<*>, name: String): T {
        cache[type to name]?.let { return it }
        var parent: Class<*>? = type.superclass
        while (parent != null) {
            cache[parent to name]?.let { return it }
            parent = parent.superclass
        }
        error("member_not_prepared：${type.name}#$name")
    }
    override fun close() { groups.clear(); fields.clear(); calls.clear() }
}
