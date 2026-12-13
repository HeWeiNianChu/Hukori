package com.hewei.hukori.discovery

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.luckypray.dexkit.DexKitBridge
import java.io.File

internal fun interface ApplicationDexScanner {
    fun scan(bytes: ByteArray, feature: String): List<SystemMethodDescriptor>

}
private object NativeApplicationDexScanner : ApplicationDexScanner {
    override fun scan(bytes: ByteArray, feature: String): List<SystemMethodDescriptor> {
        DexKitNativeLibrary.load()
        return DexKitBridge.create(arrayOf(bytes)).use { bridge ->
            check(bridge.isValid) { "dex_unavailable：无法解析应用 DEX" }
            check(bridge.getDexNum() == 1) { "dex_container_unsupported：需要逐逻辑 DEX 校验来源" }
            bridge.setThreadNum(1)
            bridge.findMethod { matcher { usingStrings(feature) } }.map {
                SystemMethodDescriptor(it.declaredClassName, it.name, it.paramTypeNames.toList(), it.returnTypeName)
            }
        }
    }

}

/** Shared by the Android discovery service and owned-process native validation. */
class DexKitResolver internal constructor(cacheDirectory: String, private val scanner: ApplicationDexScanner) : AutoCloseable {
    constructor(cacheDirectory: String) : this(cacheDirectory, NativeApplicationDexScanner)
    private val cache = DexResultCache(File(cacheDirectory), 32)
    private val workers = DexPreparationWorkers()
    private val closed = java.util.concurrent.atomic.AtomicBoolean()
    private data class SearchIdentity(val pkg: String, val version: Long, val feature: String, val paths: List<String>)
    @Volatile private var previousSearch: SearchIdentity? = null
    override fun close() { closed.set(true);previousSearch = null;workers.close() }
    fun awaitClosed(timeoutMillis: Long): Boolean = workers.awaitClosed(timeoutMillis)

    @Synchronized fun resolve(specification: String, apkPaths: Array<String>, version: Long): String {
        check(!closed.get()) { "dex_resolver_closed" }
        require(specification.length <= 8192)
        val spec = Wire.json.decodeFromString<HookSpec>(specification)
        require(spec.packageName != "android") { "系统方法使用明确签名；DexKit 查找用于应用 APK" }
        require(spec.matchString.length in 3..256) { "输入至少三个字符的唯一字符串特征" }
        val search = SearchIdentity(spec.packageName, version, spec.matchString, apkPaths.sorted())
        val repeated = previousSearch == search
        // Every lookup hashes all content. A repeated query need not repeat feature filtering
        // during hashing; a changed/missing cache still gets the same conservative byte check.
        val inputs = DexInputs.capture(apkPaths.map(::File), 128, if (repeated) null else spec.matchString)
        val key = dexHash(buildJsonObject {
            put("format", "hukori-app-dex/3;dexkit/2.3.0")
            put("package", spec.packageName); put("version", version); put("feature", spec.matchString)
            put("inputs", inputs.identity)
        }.toString().toByteArray())
        val cached = cache.read(key)?.let { body -> runCatching {
            body.toDexMatch().also { check(inputs.contains(it.path, it.entry)) }
        }.getOrNull() }
        val match = cached ?: run {
            val feature = if (repeated) DexFeatureSearch.forFeature(spec.matchString) else null
            val matches = applicationDexBatches(inputs.entries.filter { it.mayContainFeature }).flatMap { batch ->
                workers.map(batch) { input ->
                    val bytes = inputs.readVerified(input)
                    val singleDex = java.nio.ByteBuffer.wrap(bytes, 32, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int == bytes.size
                    val descriptors = if (feature != null && singleDex && !feature.contains(bytes)) emptyList()
                        else scanner.scan(bytes, spec.matchString)
                    descriptors.map { descriptor ->
                        SystemDexMatch(input.file.path, input.entry, descriptor)
                    }
                }.flatten()
            }
            // Do not collapse identical signatures in different APKs or DEX entries.
            require(matches.size == 1) { if (matches.isEmpty()) "method_not_found：没有匹配方法"
                else "ambiguous_method：匹配到 ${matches.size} 个来源，请增加约束" }
            matches.single()
        }
        inputs.validateUnchanged()
        check(!closed.get()) { "dex_resolver_closed" }
        if (cached == null) { cache.write(key, match.toCacheJson()); cache.prune() }
        previousSearch = search
        val method = match.descriptor
        // A query cache must never restore a previous phase, expression, process or callback budget.
        return Wire.json.encodeToString(spec.copy(className = method.owner, methodName = method.name,
            parameterTypes = method.parameters, returnType = method.result))
    }
}

/** Bounded preparation batches; a single larger DEX retains the existing per-DEX budget. */
internal fun applicationDexBatches(entries: List<DexInputs.Entry>, limit: Long = minOf(64L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 4)): List<List<DexInputs.Entry>> {
    require(limit > 0)
    val batches = ArrayList<List<DexInputs.Entry>>()
    var batch = ArrayList<DexInputs.Entry>()
    var size = 0L
    entries.forEach { entry ->
        if (batch.isNotEmpty() && (size + entry.size > limit || batch.size == 64)) { batches += batch; batch = ArrayList(); size = 0 }
        batch += entry; size += entry.size
    }
    if (batch.isNotEmpty()) batches += batch
    return batches
}
