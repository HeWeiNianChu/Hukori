package com.hewei.hukori.hook

import android.content.Context
import android.os.Build
import com.hewei.hukori.discovery.*
import java.io.File
import java.lang.reflect.*

/** APK/split discovery is preparation-only; cached descriptors are re-resolved in the real loader. */
internal class ScreenshotSourceMethods(context: Context, private val loader: ClassLoader) {
    private val resolver = SystemDexResolver(File(context.codeCacheDir, "hukori-screenshot-dex"))
    private val actualLoader = requireNotNull(context.classLoader)
    private val paths = SystemSourceMethods.loadedPaths(actualLoader).map(::File)
    init {
        check(context.packageName in com.hewei.hukori.model.ScreenshotNativeEvents.vendors + "com.android.systemui") { "screenshot_process_mismatch" }
        val installed = listOf(context.applicationInfo.sourceDir) + context.applicationInfo.splitSourceDirs.orEmpty()
        val loaded = paths.map { it.canonicalPath }.toSet()
        check(installed.all { File(it).canonicalPath in loaded }) { "screenshot_dex_loader_mismatch" }
    }
    fun type(name: String): Class<*>? = try { Class.forName(name, false, loader).also {
        check(it.classLoader === actualLoader) { "screenshot_loader_mismatch：$name" }
    } } catch (_: ClassNotFoundException) { null }
    private var preparation: SystemDexResolver.Preparation? = null
    private val pending = LinkedHashMap<SystemMethodQuery, Executable>()

    /** No candidate leaves this scope before the complete source set and real loader are verified. */
    fun <T> prepare(block: () -> T): T = resolver.prepareClasspath(paths, Build.FINGERPRINT.orEmpty().ifBlank { "unknown-build" }) { session ->
        check(preparation == null) { "screenshot_preparation_reentry" }
        preparation = session
        try {
            val result = block()
            if (pending.isNotEmpty()) {
                val resolved = session.locateAll(pending.keys.toList()) { match ->
                    if (match.descriptor.name == "<init>") match.descriptor.resolveConstructor(loader, actualLoader)
                    else match.descriptor.resolve(loader, actualLoader)
                }
                pending.keys.forEach { resolved.getValue(it).getOrThrow() }
            }
            result
        } finally { preparation = null; pending.clear() }
    }
    fun method(query: SystemMethodQuery): Method {
        var found: Method? = null
        requireNotNull(preparation).locate(query) { found = it.descriptor.resolve(loader, actualLoader) }
        return requireNotNull(found)
    }
    fun exact(method: Method, id: String): Method {
        queue(SystemMethodQuery(id, method.declaringClass.name, method.name,
            SystemSourceMethods.typeName(method.returnType), listOf(method.parameterTypes.map(SystemSourceMethods::typeName))), method)
        return method
    }
    fun constructor(constructor: Constructor<*>, id: String): Constructor<*> {
        queue(SystemMethodQuery(id, constructor.declaringClass.name, "<init>", "void",
            listOf(constructor.parameterTypes.map(SystemSourceMethods::typeName))), constructor)
        return constructor
    }
    private fun queue(query: SystemMethodQuery, executable: Executable) {
        check(preparation != null && executable.declaringClass.classLoader === actualLoader) { "screenshot_loader_mismatch" }
        check(executable !is Method || !Modifier.isAbstract(executable.modifiers)) { "screenshot_abstract_method" }
        check(pending.size < 128) { "screenshot_preparation_budget" }
        pending[query] = executable
        executable.isAccessible = true
    }
    fun field(type: Class<*>, name: String, expected: Class<*>) = type.getDeclaredField(name).apply {
        check(this.type == expected) { "screenshot_field_mismatch：${type.name}#$name" }; isAccessible = true
    }
}
