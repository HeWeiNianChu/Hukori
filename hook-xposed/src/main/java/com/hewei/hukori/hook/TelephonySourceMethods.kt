package com.hewei.hukori.hook

import android.os.Build
import com.hewei.hukori.discovery.SystemDexResolver
import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery
import java.io.File
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** One bounded preparation, grouped by the actual declaring loader (including boot telephony). */
internal class TelephonySourceMethods(private val loader: ClassLoader, cache: File,
    private val resolver: SystemDexResolver = SystemDexResolver(cache),
    private val buildIdentity: () -> String = { Build.FINGERPRINT.orEmpty() },
    private val sourcePaths: (ClassLoader?) -> List<File> = { actual ->
        if (actual == null || actual === Any::class.java.classLoader)
            System.getenv("BOOTCLASSPATH").orEmpty().split(File.pathSeparator).filter(String::isNotBlank).map(::File)
        else SystemSourceMethods.loadedPaths(actual).map(::File)
    }) {
    private val pending = LinkedHashMap<SystemMethodQuery, Executable>()
    private val preparing = java.util.concurrent.atomic.AtomicReference<Thread?>()
    private class Invocation(val caller: Method, val candidates: List<Method>) { var selected: Method? = null }
    private val invocations = ArrayList<Invocation>()
    fun type(name: String): Class<*> = Class.forName(name, false, loader)
    fun optionalType(name: String): Class<*>? = try { type(name) } catch (_: ClassNotFoundException) { null }
    fun <T> prepare(block: () -> T): T {
        check(preparing.compareAndSet(null, Thread.currentThread())) { "telephony_preparation_reentry" }
        try {
            val value = block()
            pending.entries.groupBy { it.value.declaringClass.classLoader }.forEach { (actual, entries) ->
                val paths = sourcePaths(actual)
                check(paths.isNotEmpty()) { "telephony_loader_paths_missing" }
                val choices = invocations.filter { it.caller.declaringClass.classLoader === actual }.associateWith { selection ->
                    selection.candidates.associateWith { candidate ->
                        query(selection.caller).copy(invokes = listOf(descriptor(candidate)))
                    }
                }
                // Identical queries can share work; results still retain every DEX source.
                val queries = (entries.map { it.key } + choices.values.flatMap { it.values }).distinct()
                val results = resolver.prepareClasspath(paths, buildIdentity().ifBlank { "unknown-build" }) { preparation ->
                    preparation.locateAll(queries) { match ->
                        if (match.descriptor.name == "<init>") match.descriptor.resolveConstructor(loader, actual)
                        else match.descriptor.resolve(loader, actual)
                    }
                }
                entries.forEach { results.getValue(it.key).getOrThrow() }
                choices.forEach { (selection, candidates) ->
                    candidates.values.forEach { candidate -> results.getValue(candidate).exceptionOrNull()?.let { error ->
                        if (error !is IllegalStateException || error.message?.startsWith("method_not_found：") != true) throw error
                    } }
                    val found = candidates.filterValues { results.getValue(it).isSuccess }.keys
                    check(found.size == 1) { "telephony_invocation_not_unique:${selection.caller.name}" }
                    selection.selected = found.single()
                }
            }
            return value
        } finally { pending.clear(); invocations.clear(); preparing.set(null) }
    }
    fun method(owner: Class<*>, name: String, result: Class<*>, vararg parameters: Class<*>): Method =
        owner.getDeclaredMethod(name, *parameters).apply {
            check(returnType == result && !Modifier.isAbstract(modifiers)) { "telephony_signature_mismatch:$name" }
            queue(this)
        }
    fun optionalMethod(owner: Class<*>, name: String, result: Class<*>, vararg parameters: Class<*>): Method? =
        try { method(owner, name, result, *parameters) } catch (_: NoSuchMethodException) { null }
    /** A verified renamed profile still requires its complete descriptor and body anchors. */
    fun anchored(owner: Class<*>, name: String, result: Class<*>, parameters: List<Class<*>>, strings: List<String>): Method =
        owner.getDeclaredMethod(name, *parameters.toTypedArray()).apply {
            check(returnType == result && !Modifier.isAbstract(modifiers)) { "telephony_signature_mismatch:$name" }
            queue(this, strings)
        }
    fun constructors(owner: Class<*>, accepts: (List<String>) -> Boolean): List<Constructor<*>> =
        owner.declaredConstructors.toList().also { all ->
            check(all.isNotEmpty() && all.size <= 16 && all.all { accepts(it.parameterTypes.map(SystemSourceMethods::typeName)) }) { "telephony_constructor_layout" }
            all.forEach { queue(it) }
        }
    fun exact(descriptor: SystemMethodDescriptor): Method = descriptor.resolve(loader, type(descriptor.owner).classLoader).also { queue(it) }
    /** Select the helper actually invoked by this body, not whichever same-named class exists. */
    fun invoked(caller: Method, candidates: List<Method>): () -> Method {
        checkPreparing()
        require(candidates.isNotEmpty() && candidates.size <= 4)
        val selection = Invocation(caller, candidates).also(invocations::add)
        return { requireNotNull(selection.selected) { "telephony_invocation_unprepared" } }
    }
    /** Validate a complete, source-reviewed call edge in the same preparation as its target. */
    fun requireInvokes(caller: Method, vararg called: Method) {
        checkPreparing()
        val existing = pending.entries.single { it.value == caller }.key
        pending.remove(existing)
        pending[existing.copy(invokes = (existing.invokes + called.map(::descriptor)).distinct())] = caller
    }
    fun field(owner: Class<*>, name: String, expected: String) = SystemSourceMethods.field(owner, name, expected)
    private fun queue(member: Executable, strings: List<String> = emptyList()) {
        checkPreparing()
        check(pending.size < 128) { "telephony_preparation_budget" }
        member.isAccessible = true
        val previous = pending.entries.singleOrNull { it.value == member }?.key
        if (previous != null) pending.remove(previous)
        val next = previous ?: query(member)
        pending[next.copy(strings = (next.strings + strings).distinct())] = member
    }
    private fun checkPreparing() = check(preparing.get() === Thread.currentThread()) { "telephony_preparation_closed_or_wrong_thread" }
    private fun descriptor(method: Method) = SystemMethodDescriptor(method.declaringClass.name, method.name,
        method.parameterTypes.map(SystemSourceMethods::typeName), SystemSourceMethods.typeName(method.returnType))
    private fun query(member: Executable): SystemMethodQuery {
        val name = if (member is Method) member.name else "<init>"
        return SystemMethodQuery("telephony/${member.declaringClass.name}#$name/1", member.declaringClass.name,
            name, if (member is Method) SystemSourceMethods.typeName(member.returnType) else "void",
            listOf(member.parameterTypes.map(SystemSourceMethods::typeName)))
    }
}
