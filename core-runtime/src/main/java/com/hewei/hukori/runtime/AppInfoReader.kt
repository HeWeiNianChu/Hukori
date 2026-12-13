package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.Collections

/** Platform reads are made only on a control-domain worker. Invalidation callbacks only discard data. */
interface AppInfoSource : AutoCloseable {
    fun watch(userId: Int, invalidate: (String?) -> Unit): AutoCloseable?
    fun names(userId: Int, token: RunToken): List<AppInfoCandidate>
    fun foreground(userId: Int, displayId: Int, token: RunToken): String?
    fun read(userId: Int, packageName: String, groups: Set<AppInfoFieldGroup>, displayId: Int, token: RunToken): AppInfoBatch
    override fun close() {}
}
data class AppInfoCandidate(val packageName: String, val appLabel: String, val userId: Int) {
    fun asMap(): Map<String, Any> = mapOf("packageName" to packageName, "appLabel" to appLabel, "userId" to userId)
}
/** Stable absent/optional metadata may be cached; transient read failures must not be. */
data class AppInfoGroupData(val values: Map<String, Any?>, val unavailable: Map<String, String> = emptyMap(), val cacheable: Boolean = true)
data class AppInfoBatch(val found: Boolean, val groups: Map<AppInfoFieldGroup, AppInfoGroupData> = emptyMap())

/** Cache lifetime is the binding's prepared + in-flight leases, not the whole system process. */
class AppInfoReader(private val source: AppInfoSource, private val currentUser: Int,
    private val maxEntries: Int = 256, private val maxBytes: Int = 16 * 1024 * 1024) : AutoCloseable {
    private data class Key(val user: Int, val pkg: String)
    private data class Cached(val data: AppInfoGroupData, val bytes: Int)
    private class User(var generation: Long = 0, var watcher: AutoCloseable? = null,
        var names: Map<String, List<AppInfoCandidate>>? = null)
    private val lock = Any()
    private val users = HashMap<Int, User>()
    private val cache = LinkedHashMap<Key, Map<AppInfoFieldGroup, Cached>>(32, .75f, true)
    private var retainedBytes = 0
    private var closed = false

    fun invalidate(userId: Int, packageName: String?) = synchronized(lock) {
        users[userId]?.let { it.generation++; it.names = null }
        val keys = cache.keys.filter { it.user == userId && (packageName == null || it.pkg == packageName) }
        keys.forEach(::remove)
    }
    private fun remove(key: Key) { cache.remove(key)?.values?.forEach { retainedBytes -= it.bytes } }
    private fun owner(userId: Int): User {
        val owner = synchronized(lock) {
            check(!closed) { "应用信息读取器已关闭" }
            require(userId in users || users.size < 8) { "应用信息用户缓存已满" }
            users.getOrPut(userId) { User() }
        }
        if(owner.watcher == null) {
            // No cache without a reliable change source. A new explicit query may retry a
            // failed registration; there is no background retry or refresh timer.
            owner.watcher = source.watch(userId) { invalidate(userId, it) }
        }
        return owner
    }
    private fun generation(owner: User) = synchronized(lock) { check(!closed); owner.generation }
    private fun checkGeneration(owner: User, generation: Long, token: RunToken) {
        token.check()
        check(generation(owner) == generation) { "读取期间应用或配置发生变化，请重新执行查询" }
    }
    fun read(spec: AppInfoSpec, token: RunToken): Map<String, Any?> {
        AppInfoAction.validate(spec); token.check()
        val user = if(spec.userId == "CURRENT") currentUser else spec.userId.toInt()
        val owner = owner(user)
        val stamp = generation(owner)
        val pkg = when(spec.target) {
            AppInfoTarget.PACKAGE_NAME -> spec.query
            AppInfoTarget.FOREGROUND -> source.foreground(user, spec.displayId.toInt(), token).also { checkGeneration(owner, stamp, token) }
                ?: return freeze(AppInfoGroupData(mapOf("status" to "NOT_FOUND", "userId" to user, "reason" to "当前显示屏没有此用户的前台应用"))).data.values
            AppInfoTarget.APP_NAME -> {
                var index = synchronized(lock) { owner.names }
                if(index == null) {
                    val names = source.names(user, token)
                    require(names.size <= AppInfoAction.MAX_PACKAGES && names.all { it.userId == user }) { "应用名称索引超出预算或用户不符" }
                    require(names.sumOf { it.packageName.length.toLong() + it.appLabel.length } <= 2 * 1024 * 1024) { "应用名称索引过大" }
                    index = names.groupBy { it.appLabel }
                    checkGeneration(owner, stamp, token)
                    if(owner.watcher != null) synchronized(lock) { if(owner.generation == stamp) owner.names = index }
                }
                val matches = index[spec.query].orEmpty().distinctBy { it.packageName }.sortedBy { it.packageName }
                checkGeneration(owner, stamp, token)
                if(matches.size != 1) return freeze(AppInfoGroupData(mapOf("status" to if(matches.isEmpty()) "NOT_FOUND" else "AMBIGUOUS",
                    "query" to spec.query, "userId" to user, "candidates" to matches.map(AppInfoCandidate::asMap),
                    "reason" to if(matches.isEmpty()) "没有名称精确匹配的应用" else "应用同名，请改用候选包名"))).data.values
                matches.single().packageName
            }
        }
        val key = Key(user, pkg)
        val existing = synchronized(lock) { cache[key].orEmpty() }
        val needed = spec.groups.filterTo(linkedSetOf()) { it.dynamic || it !in existing || owner.watcher == null }
        val loaded = if(needed.isEmpty()) AppInfoBatch(true) else source.read(user, pkg, needed, spec.displayId.toInt(), token)
        checkGeneration(owner, stamp, token)
        if(!loaded.found) {
            synchronized(lock) { remove(key) }
            return mapOf("status" to "NOT_FOUND", "packageName" to pkg, "userId" to user, "reason" to "目标用户未安装此包或包不可见")
        }
        val new = loaded.groups.mapValues { (_, data) -> freeze(data) }
        check(new.keys.containsAll(needed)) { "应用信息后端未返回所请求的字段组" }
        if(owner.watcher != null) synchronized(lock) {
            if(!closed && owner.generation == stamp) {
                val keep = (existing + new.filterKeys { !it.dynamic }).filterValues { it.data.cacheable }
                remove(key)
                if(keep.isNotEmpty()) {
                    cache[key] = keep; retainedBytes += keep.values.sumOf { it.bytes }
                    while(cache.size > maxEntries || retainedBytes > maxBytes) remove(cache.keys.first())
                }
            }
        }
        val values = linkedMapOf<String, Any?>("status" to "FOUND", "packageName" to pkg, "userId" to user)
        val missing = linkedMapOf<String, String>()
        for(group in spec.groups) {
            val data = (new[group] ?: existing[group] ?: error("缺少请求的字段组")).data
            missing.putAll(data.unavailable)
            group.keys.forEach { field ->
                values[field] = data.values[field]
                data.unavailable[field]?.let { missing[field] = it }
                if(field !in data.values && field !in missing) missing[field] = "后端未提供此字段"
            }
        }
        values["unavailable"] = missing
        checkGeneration(owner, stamp, token)
        // A frozen result cannot let script consumers modify the next query's cached values.
        return freeze(AppInfoGroupData(values)).data.values
    }
    fun retainedEntryCount() = synchronized(lock) { cache.size }
    fun retainedByteCount() = synchronized(lock) { retainedBytes }
    override fun close() {
        val owners = synchronized(lock) { closed = true; cache.clear(); retainedBytes = 0; users.values.toList().also { list -> list.forEach { it.names = null } } }
        var failure: Throwable? = null
        owners.forEach { owner ->
            try { owner.watcher?.close(); owner.watcher = null }
            catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) }
        }
        if(failure == null) synchronized(lock) { users.clear() }
        try { source.close() } catch(t: Throwable) { if(failure == null) failure = t else failure!!.addSuppressed(t) }
        failure?.let { throw it }
    }
    private fun freeze(data: AppInfoGroupData): Cached {
        var bytes = 0L
        var items = 0
        fun freeze(value: Any?, depth: Int): Any? {
            require(depth <= 12 && ++items <= 100000) { "应用信息结构超出预算" }
            bytes += when(value) { is String -> value.length.toLong() * 2 + 16; else -> 24 }
            require(bytes <= AppInfoAction.MAX_RESULT_BYTES) { "应用信息结果超过 1 MiB" }
            return when(value) {
                is Map<*, *> -> Collections.unmodifiableMap(value.entries.associate { (key, v) ->
                    require(key is String); freeze(key, depth + 1); key to freeze(v, depth + 1)
                })
                is List<*> -> Collections.unmodifiableList(value.map { freeze(it, depth + 1) })
                null, is String, is Boolean, is Int, is Long, is Double, is Float -> value
                else -> error("应用信息包含非数据类型")
            }
        }
        @Suppress("UNCHECKED_CAST") val values = freeze(data.values, 0) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST") val unavailable = freeze(data.unavailable, 0) as Map<String, String>
        return Cached(AppInfoGroupData(values, unavailable, data.cacheable), bytes.toInt())
    }
}
