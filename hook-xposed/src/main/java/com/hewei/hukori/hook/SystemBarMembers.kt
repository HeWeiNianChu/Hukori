package com.hewei.hukori.hook

import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.runtime.CapabilityUnavailable
import java.lang.reflect.Field
import java.lang.reflect.Method

/** Exact, preparation-only lookup. Hook methods are published only after the shared DEX boundary. */
internal class SystemBarMembers(val loader: ClassLoader,
    private val verification: ((Map<String, Method>) -> Map<String, Method>)? = null,
    private val ownerAvailable: ((String) -> Boolean)? = null) {
    private val types = HashMap<String, Class<*>>()
    private val selected = LinkedHashMap<String, Method>()
    fun type(name: String): Class<*> = types.getOrPut(name) {
        when (name) {
            "void" -> Void.TYPE
            "int" -> Integer.TYPE
            "boolean" -> java.lang.Boolean.TYPE
            "float" -> java.lang.Float.TYPE
            "long" -> java.lang.Long.TYPE
            "int[]" -> IntArray::class.java
            "boolean[]" -> BooleanArray::class.java
            else -> if (name.endsWith("[]")) java.lang.reflect.Array.newInstance(type(name.removeSuffix("[]")), 0).javaClass
                else Class.forName(name, false, loader)
        }
    }
    fun optionalType(name: String): Class<*>? = try {
        if (ownerAvailable?.invoke(name) == false) null else type(name)
    } catch (_: ClassNotFoundException) { null }
    fun field(owner: String, name: String, expected: String? = null): Field {
        if (ownerAvailable?.invoke(owner) == false) throw NoSuchFieldException("missing_sample_owner:$owner")
        var c: Class<*>? = type(owner)
        while (c != null) {
            val current = c
            try {
                return current.getDeclaredField(name).apply {
                    check(expected == null || SystemSourceMethods.typeName(this.type) == expected) { "system_bar_field: $owner#$name" }
                    isAccessible = true
                }
            } catch (_: NoSuchFieldException) { c = current.superclass }
        }
        throw NoSuchFieldException("$owner#$name")
    }
    fun optionalField(owner: String, name: String, expected: String? = null): Field? =
        try { field(owner, name, expected) } catch (_: NoSuchFieldException) { null }

    fun method(owner: String, name: String, result: String, vararg parameters: String): Method {
        if (ownerAvailable?.invoke(owner) == false) throw NoSuchMethodException("missing_sample_owner:$owner")
        var c: Class<*>? = type(owner)
        val args = parameters.map(::type).toTypedArray()
        while (c != null) {
            val current = c
            try {
                return current.getDeclaredMethod(name, *args).apply {
                    if (SystemSourceMethods.typeName(returnType) != result) throw NoSuchMethodException("system_bar_result: $owner#$name")
                    isAccessible = true
                }
            } catch (_: NoSuchMethodException) { c = current.superclass }
        }
        throw NoSuchMethodException("$owner#$name")
    }
    fun optional(owner: String, name: String, result: String, vararg parameters: String): Method? =
        try { method(owner, name, result, *parameters) } catch (_: NoSuchMethodException) { null } catch (_: ClassNotFoundException) { null }
    fun hook(id: String, method: Method): Method = method.also {
        check(selected.put(id, it) == null) { "duplicate_system_bar_hook: $id" }
    }
    fun verifyHooks(): Map<String, Method> {
        verification?.let { return it(selected.toMap()) }
        fun descriptor(m: Method) = SystemMethodDescriptor(m.declaringClass.name, m.name,
            m.parameterTypes.map(SystemSourceMethods::typeName), SystemSourceMethods.typeName(m.returnType))
        val specs = selected.mapValues { descriptor(it.value) }
        val verified = SystemSourceMethods(loader).prepare(specs.values)
        return specs.mapValues { (id, spec) ->
            verified.getValue(spec).getOrElse { throw CapabilityUnavailable("系统栏方法未核对：$id / ${it.message}") }
        }
    }
}
