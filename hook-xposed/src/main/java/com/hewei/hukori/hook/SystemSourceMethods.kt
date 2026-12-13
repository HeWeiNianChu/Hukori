package com.hewei.hukori.hook

import android.os.Build
import com.hewei.hukori.discovery.SystemDexResolver
import com.hewei.hukori.discovery.SystemMethodDescriptor
import com.hewei.hukori.discovery.SystemMethodQuery
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method

/** Preparation only. Actual class paths, DEX contracts and loaders decide each source. */
internal class SystemSourceMethods(
    private val loader: ClassLoader,
    private val resolver: SystemDexResolver = SystemDexResolver(File("/data/system/hukori/device/system-dex-cache")),
    private val buildIdentity: () -> String = { Build.FINGERPRINT.orEmpty() },
    private val sourcePaths: (ClassLoader?) -> List<File> = { installedPaths(it) },
) {
    // A missing ROM label does not invalidate the actual input hashes and member contracts.
    private fun identity() = buildIdentity().ifBlank { "unknown-build" }

    fun service(query: SystemMethodQuery): Method {
        val expectedLoader = Class.forName(query.declaringClass, false, loader).classLoader
        var method: Method? = null
        resolver.prepareClasspath(sourcePaths(expectedLoader), identity()) { preparation ->
            preparation.locate(query) { match -> method = match.descriptor.resolve(loader, expectedLoader) }
        }
        return requireNotNull(method)
    }

    /** Related service contracts share one content-verified preparation per declaring loader. */
    fun services(queries: List<SystemMethodQuery>): Map<SystemMethodQuery, Method> {
        val result = LinkedHashMap<SystemMethodQuery, Method>()
        queries.groupBy { Class.forName(it.declaringClass, false, loader).classLoader }.forEach { (expected, group) ->
            val resolved = HashMap<SystemMethodDescriptor, Method>()
            val matches = resolver.prepareClasspath(sourcePaths(expected), identity()) { preparation ->
                preparation.locateAll(group) { match -> resolved[match.descriptor] = match.descriptor.resolve(loader, expected) }
            }
            group.forEach { query -> result[query] = resolved.getValue(matches.getValue(query).getOrThrow().descriptor) }
        }
        return result
    }

    fun resolve(query: SystemMethodQuery, files: List<File>, actualLoader: ClassLoader, expectedLoader: ClassLoader?): Method {
        val loaded = sourcePaths(expectedLoader).map { it.canonicalPath }.toSet()
        check(files.all { it.canonicalPath in loaded }) { "dex_loader_mismatch：${query.id} 的输入不属于实际加载器" }
        var method: Method? = null
        resolver.locate(query, files, identity()) { match -> method = match.descriptor.resolve(actualLoader, expectedLoader) }
        return requireNotNull(method)
    }

    fun resolveOrNull(query: SystemMethodQuery, files: List<File>, actualLoader: ClassLoader, expectedLoader: ClassLoader?): Method? =
        try { resolve(query, files, actualLoader, expectedLoader) }
        catch (_: com.hewei.hukori.discovery.SystemMethodNotFoundException) { null }

    /** Batch preparation for application sources. Every query keeps its own failure and loader check. */
    fun prepare(descriptors: Collection<SystemMethodDescriptor>): Map<SystemMethodDescriptor, Result<Method>> {
        val result = LinkedHashMap<SystemMethodDescriptor, Result<Method>>()
        val owners = descriptors.distinct().associateWith { runCatching { Class.forName(it.owner, false, loader).classLoader } }
        owners.filterValues { it.isFailure }.forEach { (spec, value) -> result[spec] = Result.failure(requireNotNull(value.exceptionOrNull())) }
        owners.filterValues { it.isSuccess }.keys.groupBy { owners.getValue(it).getOrThrow() }.forEach { (expectedLoader, specs) ->
            val queries = specs.associateWith { spec -> SystemMethodQuery("application/${spec.owner}#${spec.name}/1",
                spec.owner, spec.name, spec.result, listOf(spec.parameters)) }
            try {
                val methods = HashMap<SystemMethodDescriptor, Method>()
                val matches = resolver.prepareClasspath(sourcePaths(expectedLoader), identity()) { preparation ->
                    preparation.locateAll(queries.values.toList()) { match ->
                        methods[match.descriptor] = match.descriptor.resolve(loader, expectedLoader)
                    }
                }
                specs.forEach { spec -> result[spec] = matches.getValue(queries.getValue(spec)).map { methods.getValue(it.descriptor) } }
            } catch (failure: Throwable) { specs.forEach { result[it] = Result.failure(failure) } }
        }
        return result
    }

    /** Complete reflected layouts narrow a query; no member is hooked until DexKit validates it. */
    fun serviceVariant(id: String, variants: List<SystemMethodDescriptor>, strings: List<String> = emptyList()): Method {
        val targets = variants.mapNotNull { spec ->
            try { spec.resolve(loader, Class.forName(spec.owner, false, loader).classLoader) }
            catch (_: ClassNotFoundException) { null }
            catch (_: NoSuchMethodException) { null }
        }
        check(targets.size == 1) { if (targets.isEmpty()) "method_not_found：$id" else "ambiguous_method：$id 完整签名匹配不唯一" }
        val spec = variants.single { candidate -> targets.single().let { method ->
            candidate.owner == method.declaringClass.name && candidate.name == method.name &&
                candidate.parameters == method.parameterTypes.map(::typeName) && candidate.result == typeName(method.returnType)
        } }
        return service(SystemMethodQuery(id, spec.owner, spec.name, spec.result, listOf(spec.parameters), strings))
    }

    companion object {
        private fun installedPaths(expectedLoader: ClassLoader?): List<File> =
            (if (expectedLoader == null || expectedLoader === Any::class.java.classLoader)
                System.getenv("BOOTCLASSPATH").orEmpty().split(File.pathSeparator).filter(String::isNotBlank).map { File(it).canonicalPath }.toSet()
            else loadedPaths(expectedLoader)).map(::File).also { check(it.isNotEmpty()) { "dex_loader_paths_missing" } }
        fun typeName(type: Class<*>): String = if (type.isArray) "${typeName(type.componentType!!)}[]" else type.name
        fun field(type: Class<*>, name: String, expected: String): Field = type.getDeclaredField(name).apply {
            check(typeName(this.type) == expected) { "field_mismatch：${type.name}#$name" }; isAccessible = true
        }
        /** Reading the installed path list does not enumerate classes or construct another loader. */
        internal fun loadedPaths(loader: ClassLoader): Set<String> {
            fun get(target: Any, name: String): Any? {
                var type: Class<*>? = target.javaClass
                while (type != null) {
                    try { return type.getDeclaredField(name).apply { isAccessible = true }.get(target) }
                    catch (_: NoSuchFieldException) { type = type.superclass }
                }
                throw NoSuchFieldException(name)
            }
            val pathList = requireNotNull(get(loader, "pathList"))
            val elements = get(pathList, "dexElements") as Array<*>
            return elements.mapNotNull { element -> element?.let { get(it, "dexFile") } }.map { dex ->
                File(dex.javaClass.getMethod("getName").invoke(dex) as String).canonicalPath
            }.toSet()
        }
    }
}

/** Layouts backed by the per-version source/sample matrix; never mapped with `SDK == 33 else 36`. */
internal object SystemSourceContracts {
    val bootPhases = listOf(listOf("int"), listOf("com.android.server.utils.TimingsTraceAndSlog", "int")).map {
        SystemMethodDescriptor("com.android.server.SystemServiceManager", "startBootPhase", it, "void")
    }
    val credentialCommits = listOf("onPostPasswordChanged", "onPostLockCredentialChanged").map {
        SystemMethodDescriptor("com.android.server.locksettings.LockSettingsService", it,
            listOf("com.android.internal.widget.LockscreenCredential", "int"), "void")
    }
    private const val audio = "com.android.server.audio.AudioDeviceInventory"
    private const val clipboard = "com.android.server.clipboard.ClipboardService"
    val headsets = listOf(
        listOf("boolean", "int", "java.lang.String", "java.lang.String"),
        listOf("android.media.AudioDeviceAttributes", "boolean", "boolean"),
        listOf("android.media.AudioDeviceAttributes", "boolean", "boolean", "android.bluetooth.BluetoothDevice"),
        listOf("android.media.AudioDeviceAttributes", "boolean", "boolean", "android.bluetooth.BluetoothDevice", "boolean"),
    ).map { SystemMethodDescriptor(audio, "handleDeviceConnection", it, "boolean") }
    val clipboards = listOf("PerUserClipboard", "Clipboard").map {
        SystemMethodDescriptor(clipboard, "setPrimaryClipInternalNoClassifyLocked",
            listOf("$clipboard\$$it", "android.content.ClipData", "int", "java.lang.String"), "void")
    }
    val legacyClipboard = SystemMethodDescriptor(clipboard, "setPrimaryClipInternalLocked",
        listOf("$clipboard\$PerUserClipboard", "android.content.ClipData", "int", "java.lang.String"), "void")
    val oldClipboard = SystemMethodDescriptor(clipboard, "setPrimaryClipInternal",
        listOf("$clipboard\$PerUserClipboard", "android.content.ClipData", "int"), "void")
    data class Broadcast(val method: SystemMethodDescriptor, val user: Int, val uid: Int, val intent: Int = 3)
    private val process = "com.android.server.am.ProcessRecord"
    private val broadcastPrefix = listOf(process, "java.lang.String", "java.lang.String", "android.content.Intent", "java.lang.String")
    private val legacyBroadcast = broadcastPrefix + listOf("android.content.IIntentReceiver", "int", "java.lang.String", "android.os.Bundle", "java.lang.String[]", "java.lang.String[]")
    private val legacyTail = listOf("int", "android.os.Bundle", "boolean", "boolean", "int", "int", "int", "int", "int", "boolean", "android.os.IBinder", "int[]")
    private val tracedBroadcast = broadcastPrefix + listOf(process, "android.content.IIntentReceiver", "int", "java.lang.String", "android.os.Bundle",
        "java.lang.String[]", "java.lang.String[]", "java.lang.String[]", "int", "android.app.BroadcastOptions", "boolean", "boolean",
        "int", "int", "int", "int", "int", "android.app.BackgroundStartPrivileges", "int[]", "java.util.function.BiFunction")
    val broadcasts = listOf(
        Broadcast(SystemMethodDescriptor("com.android.server.am.ActivityManagerService", "broadcastIntentLocked",
            listOf(process, "java.lang.String", "android.content.Intent", "java.lang.String", "android.content.IIntentReceiver", "int", "java.lang.String",
                "android.os.Bundle", "java.lang.String[]", "int", "android.os.Bundle", "boolean", "boolean", "int", "int", "int", "int", "int", "boolean"), "int"), 17, 14, 2),
        Broadcast(SystemMethodDescriptor("com.android.server.am.ActivityManagerService", "broadcastIntentLocked",
            broadcastPrefix + listOf("android.content.IIntentReceiver", "int", "java.lang.String", "android.os.Bundle", "java.lang.String[]", "int", "android.os.Bundle",
                "boolean", "boolean", "int", "int", "int", "int", "int", "boolean", "int[]"), "int"), 18, 15),
        Broadcast(SystemMethodDescriptor("com.android.server.am.ActivityManagerService", "broadcastIntentLocked", legacyBroadcast + legacyTail, "int"), 19, 16),
        Broadcast(SystemMethodDescriptor("com.android.server.am.ActivityManagerService", "broadcastIntentLocked", legacyBroadcast + "java.lang.String[]" + legacyTail, "int"), 20, 17),
        Broadcast(SystemMethodDescriptor("com.android.server.am.ActivityManagerService", "broadcastIntentLockedTraced", tracedBroadcast, "int"), 21, 18),
        Broadcast(SystemMethodDescriptor("com.android.server.am.BroadcastController", "broadcastIntentLockedTraced", tracedBroadcast + "com.android.server.am.BroadcastSentEventRecord", "int"), 21, 18),
    )
    val ime = SystemMethodQuery("ime.visibility/1", "com.android.server.wm.ImeInsetsSourceProvider", "updateVisibility", "void", listOf(emptyList()))
    val baseIme = SystemMethodQuery("ime.visibility.base/1", "com.android.server.wm.InsetsSourceProvider", "updateVisibility", "void", listOf(emptyList()))
    val battery = SystemMethodQuery("battery.commit/1", "com.android.server.BatteryService", "processValuesLocked", "void", listOf(listOf("boolean")))
}
