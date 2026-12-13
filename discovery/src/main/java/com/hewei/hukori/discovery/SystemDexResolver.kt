package com.hewei.hukori.discovery

import kotlinx.serialization.json.*
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.enums.StringMatchType
import java.io.File
import java.lang.reflect.Method
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Modifier

/** Internal preparation contract; neither a sharing format nor a user-configurable HookSpec. */
data class SystemMethodQuery(
    val id: String,
    val declaringClass: String,
    val name: String,
    val returnType: String,
    val parameters: List<List<String>>,
    val strings: List<String> = emptyList(),
    val nestedClass: Boolean = false,
    val revision: Int = 1,
    val namePrefix: Boolean = false,
    val invokes: List<SystemMethodDescriptor> = emptyList(),
) {
    init {
        require(id.isNotBlank() && declaringClass.isNotBlank() && name.isNotBlank())
        require(parameters.isNotEmpty() && parameters.size <= 16 && parameters.distinct().size == parameters.size)
        require(parameters.all { it.size <= 128 })
        require(invokes.size <= 16 && invokes.distinct().size == invokes.size)
        require(invokes.all { it.owner.isNotBlank() && it.name.isNotBlank() && it.result.isNotBlank() })
    }
    internal fun accepts(value: SystemMethodDescriptor): Boolean =
        (if (nestedClass) value.owner.startsWith("$declaringClass\$") else value.owner == declaringClass) &&
            (if (namePrefix) value.name.startsWith(name) else value.name == name) &&
            value.result == returnType && value.parameters in parameters

    internal fun identity() = buildJsonObject {
        put("id", id); put("owner", declaringClass); put("name", name); put("result", returnType)
        put("parameters", JsonArray(parameters.map { JsonArray(it.map(::JsonPrimitive)) }))
        put("strings", JsonArray(strings.map(::JsonPrimitive))); put("nested", nestedClass); put("revision", revision)
        put("namePrefix", namePrefix)
        put("invokes", JsonArray(invokes.map { method -> buildJsonObject {
            put("owner", method.owner); put("name", method.name); put("result", method.result)
            put("parameters", JsonArray(method.parameters.map(::JsonPrimitive)))
        } }))
    }.toString()
}

data class SystemMethodDescriptor(val owner: String, val name: String, val parameters: List<String>, val result: String) {
    /** Resolve only in the caller's real loader, never by loading a second copy of system classes. */
    fun resolve(loader: ClassLoader, expectedLoader: ClassLoader?): Method =
        resolveExecutable(loader, expectedLoader) as? Method ?: error("method_required：$owner#$name")

    fun resolveConstructor(loader: ClassLoader, expectedLoader: ClassLoader?): Constructor<*> =
        resolveExecutable(loader, expectedLoader) as? Constructor<*> ?: error("constructor_required：$owner#$name")

    private fun resolveExecutable(loader: ClassLoader, expectedLoader: ClassLoader?): Executable {
        fun type(name: String): Class<*> = when (name) {
            "void" -> Void.TYPE; "boolean" -> Boolean::class.javaPrimitiveType!!
            "byte" -> Byte::class.javaPrimitiveType!!; "char" -> Char::class.javaPrimitiveType!!
            "short" -> Short::class.javaPrimitiveType!!; "int" -> Int::class.javaPrimitiveType!!
            "long" -> Long::class.javaPrimitiveType!!; "float" -> Float::class.javaPrimitiveType!!
            "double" -> Double::class.javaPrimitiveType!!
            else -> if (name.endsWith("[]")) java.lang.reflect.Array.newInstance(type(name.dropLast(2)), 0).javaClass
                else Class.forName(name, false, loader)
        }
        val ownerType = Class.forName(owner, false, loader)
        check(ownerType.classLoader === expectedLoader) { "loader_mismatch：$owner 的实际加载器与来源不符" }
        if (name == "<init>") {
            check(result == "void") { "constructor_return_mismatch" }
            return ownerType.getDeclaredConstructor(*parameters.map(::type).toTypedArray()).apply { isAccessible = true }
        }
        return ownerType.getDeclaredMethod(name, *parameters.map(::type).toTypedArray()).also {
            check(it.returnType == type(result) && !Modifier.isAbstract(it.modifiers)) { "signature_mismatch：$owner#$name" }
            it.isAccessible = true
        }
    }
}

data class SystemDexMatch(val path: String, val entry: String, val descriptor: SystemMethodDescriptor)

/** Only a completed, valid scan with no matches may select an absent optional source. */
class SystemMethodNotFoundException(id: String) : IllegalStateException("method_not_found：$id")

/** A bridge owns only one immutable DEX input. No result with a native bridge reference escapes. */
fun interface SystemDexScanner {
    fun scan(bytes: ByteArray, query: SystemMethodQuery): List<SystemMethodDescriptor>
    fun scanBatch(bytes: ByteArray, queries: List<SystemMethodQuery>): Map<SystemMethodQuery, Result<List<SystemMethodDescriptor>>> =
        queries.associateWith { query -> runCatching { scan(bytes, query) } }
}

private object NativeSystemDexScanner : SystemDexScanner {
    override fun scan(bytes: ByteArray, query: SystemMethodQuery): List<SystemMethodDescriptor> =
        scanBatch(bytes, listOf(query)).getValue(query).getOrThrow()

    override fun scanBatch(bytes: ByteArray, queries: List<SystemMethodQuery>): Map<SystemMethodQuery, Result<List<SystemMethodDescriptor>>> {
        DexKitNativeLibrary.load()
        return DexKitBridge.create(arrayOf(bytes)).use { bridge ->
            check(bridge.isValid) { "dex_unavailable：无法解析系统 DEX" }
            check(bridge.getDexNum() == 1) { "dex_container_unsupported：需要逐逻辑 DEX 校验来源" }
            bridge.setThreadNum(1)
            queries.associateWith { query -> runCatching {
                query.parameters.flatMap { params ->
                    bridge.findMethod {
                        searchPackages(query.declaringClass.substringBeforeLast('.'))
                        matcher {
                            declaredClass(query.declaringClass + if (query.nestedClass) "$" else "",
                                if (query.nestedClass) StringMatchType.StartsWith else StringMatchType.Equals)
                            name(query.name, if (query.namePrefix) StringMatchType.StartsWith else StringMatchType.Equals)
                            returnType(query.returnType); paramTypes(params)
                            query.invokes.forEach { called -> addInvoke {
                                declaredClass(called.owner); name(called.name)
                                returnType(called.result); paramTypes(called.parameters)
                            } }
                            if (query.strings.isNotEmpty()) usingStrings(query.strings, StringMatchType.Equals)
                        }
                    }.map { SystemMethodDescriptor(it.declaredClassName, it.name, it.paramTypeNames.toList(), it.returnTypeName) }
                }
            } }
        }
    }
}

/** Content-addressed, bounded system JAR/APK/DEX discovery. Called only during source preparation. */
class SystemDexResolver(directory: File, private val scanner: SystemDexScanner = NativeSystemDexScanner) {
    private val cache = DexResultCache(directory, 256)

    /** Hash once for a bounded preparation. No native bridge, open ZIP or byte array is retained.
     * Results must be consumed only after this block returns: final input validation is mandatory. */
    fun <T> prepare(paths: List<File>, buildIdentity: String, block: (Preparation) -> T): T {
        return prepareInputs(paths, buildIdentity, false, block)
    }

    /** Full installed loader input: boot class paths can exceed 32 files, including empty stubs.
     * Byte/DEX/query budgets and cross-source uniqueness are identical to explicit preparation. */
    fun <T> prepareClasspath(paths: List<File>, buildIdentity: String, block: (Preparation) -> T): T =
        prepareInputs(paths, buildIdentity, true, block)

    private fun <T> prepareInputs(paths: List<File>, buildIdentity: String, classpath: Boolean, block: (Preparation) -> T): T {
        require(buildIdentity.isNotBlank())
        val preparation = Preparation(DexInputs.capture(paths, if (classpath) 128 else 32, allowEmptyClasspathJars = classpath), buildIdentity)
        try {
            val result = block(preparation)
            preparation.finish()
            return result
        } finally { preparation.active = false }
    }

    inner class Preparation internal constructor(private val inputs: DexInputs, private val build: String) {
        internal var active = true
        private val owner = Thread.currentThread()
        private val writes = LinkedHashMap<String, SystemDexMatch>()
        private var queryCount = 0
        private fun checkActive() { check(active && Thread.currentThread() === owner) { "dex_preparation_closed_or_wrong_thread" } }
        private fun key(query: SystemMethodQuery) = dexHash(buildJsonObject {
            put("format", "hukori-system-dex/2;dexkit/2.3.0"); put("build", build); put("query", query.identity())
            put("inputs", inputs.identity)
        }.toString().toByteArray())

        fun locate(query: SystemMethodQuery, validate: (SystemDexMatch) -> Unit = {}): SystemDexMatch =
            locateAll(listOf(query), validate).getValue(query).getOrThrow()

        /** One bridge per uncached DEX for this batch; query/loader failures stay local. */
        fun locateAll(queries: List<SystemMethodQuery>, validate: (SystemDexMatch) -> Unit = {}): Map<SystemMethodQuery, Result<SystemDexMatch>> {
            checkActive()
            require(queries.isNotEmpty() && queries.size <= 128 && queries.distinct().size == queries.size)
            queryCount += queries.size
            require(queryCount <= 256) { "dex_preparation_query_budget" }
            inputs.validateUnchanged()
            val results = LinkedHashMap<SystemMethodQuery, Result<SystemDexMatch>>()
            val keys = queries.associateWith(::key)
            val pending = queries.filter { query ->
                val key = keys.getValue(query)
                val cached = runCatching {
                    val match = writes[key] ?: cache.read(key)?.toDexMatch() ?: return@runCatching null
                    check(query.accepts(match.descriptor) && inputs.contains(match.path, match.entry))
                    validate(match)
                    match
                }.getOrNull()
                if (cached == null) true else { results[query] = Result.success(cached); false }
            }
            val matches = pending.associateWith { ArrayList<SystemDexMatch>() }
            val failures = HashMap<SystemMethodQuery, Throwable>()
            if (pending.isNotEmpty()) inputs.entries.forEach { input ->
                val scanned = scanner.scanBatch(inputs.readVerified(input), pending)
                pending.forEach { query ->
                    runCatching {
                        val descriptors = scanned.getValue(query).getOrThrow()
                        descriptors.forEach { check(query.accepts(it)) { "query_mismatch：定位结果不符合完整约束" } }
                        matches.getValue(query).addAll(descriptors.map { SystemDexMatch(input.file.path, input.entry, it) })
                    }.onFailure { failures.putIfAbsent(query, it) }
                }
            }
            pending.forEach { query -> results[query] = runCatching {
                failures[query]?.let { throw it }
                val found = matches.getValue(query)
                if (found.isEmpty()) throw SystemMethodNotFoundException(query.id)
                check(found.size == 1) { "ambiguous_method：${query.id} 匹配到 ${found.size} 个来源" }
                found.single().also { validate(it); writes[keys.getValue(query)] = it }
            } }
            inputs.validateUnchanged()
            return queries.associateWith { results.getValue(it) }
        }

        internal fun finish() {
            checkActive()
            inputs.validateUnchanged()
            writes.forEach { (key, match) -> cache.write(key, match.toCacheJson()) }
            if (writes.isNotEmpty()) cache.prune()
        }
    }

    /** Does not collapse identical descriptors from different files or DEX entries. */
    fun locate(query: SystemMethodQuery, paths: List<File>, buildIdentity: String,
        validate: (SystemDexMatch) -> Unit = {}): SystemDexMatch =
        prepare(paths, buildIdentity) { it.locate(query, validate) }

    fun locateAll(queries: List<SystemMethodQuery>, paths: List<File>, buildIdentity: String,
        validate: (SystemDexMatch) -> Unit = {}): Map<SystemMethodQuery, Result<SystemDexMatch>> =
        prepare(paths, buildIdentity) { it.locateAll(queries, validate) }
}
