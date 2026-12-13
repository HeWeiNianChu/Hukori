package com.hewei.hukori.discovery

import kotlinx.serialization.json.*
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.ZipFile

internal fun dexHash(bytes: ByteArray): String = digestHex(MessageDigest.getInstance("SHA-256").digest(bytes))
private fun digestHex(digest: ByteArray): String {
    val alphabet = "0123456789abcdef"
    return CharArray(digest.size * 2).also { chars -> digest.forEachIndexed { index, byte ->
        val value = byte.toInt() and 255
        chars[index * 2] = alphabet[value ushr 4]; chars[index * 2 + 1] = alphabet[value and 15]
    } }.concatToString()
}

/** ASCII Contains has identical contiguous bytes in DEX MUTF-8. Positives still need DexKit. */
internal class DexFeatureSearch private constructor(private val pattern: ByteArray) {
    val overlap: Int get() = pattern.size - 1
    private val skip = IntArray(256) { pattern.size }.apply {
        for (index in 0 until pattern.lastIndex) this[pattern[index].toInt() and 255] = pattern.lastIndex - index
    }
    fun contains(bytes: ByteArray, count: Int = bytes.size): Boolean {
        var end = pattern.lastIndex
        while (end < count) {
            var index = pattern.lastIndex
            while (index >= 0 && bytes[end - pattern.lastIndex + index] == pattern[index]) index--
            if (index < 0) return true
            end += skip[bytes[end].toInt() and 255]
        }
        return false
    }
    companion object {
        fun forFeature(feature: String?): DexFeatureSearch? = feature?.takeIf {
            it.length in 3..256 && it.all { char -> char.code in 1..127 }
        }?.let { DexFeatureSearch(it.toByteArray(Charsets.US_ASCII)) }
    }
}

/** Owned by the application discovery service; no Bridge is retained between queries. */
internal class DexPreparationWorkers : AutoCloseable {
    private val closed = java.util.concurrent.atomic.AtomicBoolean()
    private val executor = java.util.concurrent.ThreadPoolExecutor(2, 2, 1, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue(64), { task ->
            Thread(task, "hukori-dex-prepare").apply { isDaemon = true }
        }).apply { allowCoreThreadTimeOut(true) }

    fun <T, R> map(values: List<T>, work: (T) -> R): List<R> {
        check(!closed.get()) { "dex_resolver_closed" }
        require(values.size <= 64)
        if (values.size <= 1) return values.map(work)
        val futures = ArrayList<java.util.concurrent.Future<R>>()
        val results = ArrayList<R>()
        var failure: Throwable? = null
        var interrupted = false
        try {
            values.forEach { value -> futures += executor.submit(java.util.concurrent.Callable { work(value) }) }
        } catch (error: Throwable) { failure = error }
        // Drain every submitted task even after failure/interruption. Future.cancel is not proof
        // that a native query exited; get() waits on a real completion notification.
        futures.forEach { future ->
            while (true) {
                try { results += future.get();break }
                catch (error: InterruptedException) { interrupted = true;if (failure == null) failure = error }
                catch (error: java.util.concurrent.ExecutionException) {
                    val cause = error.cause ?: error
                    if (failure == null) failure = cause else if (failure !== cause) failure!!.addSuppressed(cause)
                    break
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        failure?.let { throw it }
        return results
    }
    override fun close() { closed.set(true);executor.shutdown() }
    fun awaitClosed(timeoutMillis: Long): Boolean = executor.awaitTermination(timeoutMillis.coerceAtLeast(0), java.util.concurrent.TimeUnit.MILLISECONDS)
}

/** An input identity belongs to one preparation, never to a callback or a process-wide stat cache. */
internal class DexInputs private constructor(
    val entries: List<Entry>,
    val identity: JsonArray,
    private val files: Map<File, Stamp>,
) {
    data class Entry(val file: File, val entry: String, val hash: String, val size: Long, val mayContainFeature: Boolean = true)
    private data class Stamp(val size: Long, val modified: String, val key: String?)

    fun contains(path: String, entry: String): Boolean = entries.any { it.file.path == path && it.entry == entry }

    fun readVerified(input: Entry): ByteArray {
        validateUnchanged()
        return read(input.file, input.entry).also {
            check(it.size.toLong() == input.size && dexHash(it) == input.hash) { "dex_changed：${input.file}!${input.entry}" }
        }
    }

    /** Installed inputs are immutable. Detect replacement/in-place writes before publishing results. */
    fun validateUnchanged() {
        files.forEach { (file, before) -> check(stamp(file) == before) { "dex_changed：$file" } }
    }

    companion object {
        private const val MAX_DEX = 128L * 1024 * 1024
        private const val MAX_TOTAL = 512L * 1024 * 1024
        private val dexEntry = Regex("classes(?:[2-9]|[1-9][0-9]+)?\\.dex")
        private fun stamp(file: File): Stamp {
            val value = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            require(value.isRegularFile && value.size() > 0) { "dex_unavailable：$file 不可读" }
            return Stamp(value.size(), value.lastModifiedTime().toString(), value.fileKey()?.toString())
        }
        private fun boundedRead(input: InputStream, size: Long): ByteArray {
            require(size in 112..MAX_DEX) { "dex_size：DEX 大小不在预算内" }
            val bytes = ByteArray(size.toInt())
            var offset = 0
            while (offset < bytes.size) {
                val count = input.read(bytes, offset, bytes.size - offset)
                check(count > 0) { "dex_changed：DEX 提前结束" }
                offset += count
            }
            check(input.read() == -1) { "dex_changed：DEX 超过声明大小" }
            return bytes
        }
        private fun <T> withInput(file: File, entry: String, block: (InputStream, Long) -> T): T =
            if (entry.isEmpty()) file.inputStream().use { block(it, file.length()) } else ZipFile(file).use { zip ->
                val item = requireNotNull(zip.getEntry(entry)) { "dex_changed：$file!$entry" }
                zip.getInputStream(item).use { block(it, item.size) }
            }
        private fun validateMagic(bytes: ByteArray, file: File, entry: String) {
            require(bytes[0] == 100.toByte() && bytes[1] == 101.toByte() && bytes[2] == 120.toByte() &&
                bytes[3] == 10.toByte() && (4..6).all { bytes[it] in 48..57 } && bytes[7] == 0.toByte()) {
                "dex_unavailable：$file!$entry 缺少可解析 DEX"
            }
        }
        private fun read(file: File, entry: String): ByteArray = withInput(file, entry) { input, size ->
            boundedRead(input, size).also { validateMagic(it, file, entry) }
        }
        // Cache hits still hash the full content, but need no DEX-sized managed allocation.
        private fun identify(file: File, entry: String, input: InputStream, size: Long, feature: DexFeatureSearch?): Entry {
            require(size in 112..MAX_DEX) { "dex_size：DEX 大小不在预算内" }
            val header = ByteArray(112)
            java.io.DataInputStream(input).readFully(header)
            validateMagic(header, file, entry)
            val digest = MessageDigest.getInstance("SHA-256").apply { update(header) }
            // Containers/unknown layouts cannot be filtered: the scanner must report unsupported.
            var possible = feature == null || java.nio.ByteBuffer.wrap(header, 32, 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).int.toLong() != size || feature.contains(header)
            val buffer = ByteArray(minOf(65_536L, size - header.size).toInt() + (feature?.overlap ?: 0))
            var carry = if (possible) 0 else minOf(header.size, feature!!.overlap)
            header.copyInto(buffer, 0, header.size - carry, header.size)
            var remaining = size - header.size
            while (remaining > 0) {
                val count = input.read(buffer, carry, minOf(65_536L, remaining).toInt())
                check(count > 0) { "dex_changed：DEX 提前结束" }
                digest.update(buffer, carry, count); remaining -= count
                if (!possible) possible = feature!!.contains(buffer, carry + count)
                val next = if (possible) 0 else minOf(feature!!.overlap, carry + count)
                buffer.copyInto(buffer, 0, carry + count - next, carry + count)
                carry = next
            }
            check(input.read() == -1) { "dex_changed：DEX 超过声明大小" }
            return Entry(file, entry, digestHex(digest.digest()), size, possible)
        }
        fun capture(paths: List<File>, maxPaths: Int, feature: String? = null, allowEmptyClasspathJars: Boolean = false): DexInputs {
            require(paths.isNotEmpty() && paths.size <= maxPaths)
            val files = paths.map { it.canonicalFile }.sortedBy { it.path }
            require(files.distinct().size == files.size) { "重复 DEX 输入" }
            val stamps = files.associateWith(::stamp)
            val featureSearch = DexFeatureSearch.forFeature(feature)
            var total = 0L
            val identities = ArrayList<JsonElement>()
            val entries = files.flatMap { file ->
                val found = if (file.extension == "dex") {
                    require(file.length() <= MAX_TOTAL - total) { "DEX 输入超过总预算" }
                    file.inputStream().use { listOf(identify(file, "", it, file.length(), featureSearch)) }
                } else ZipFile(file).use { zip ->
                    val names = zip.entries().asSequence().map { it.name }.filter { dexEntry.matches(it) }.take(65).sorted().toList()
                    // Explicitly selected JARs require code. A complete installed class path may
                    // also contain resource stubs; keep their identity, and scan every code entry.
                    require(names.size <= 64 && names.distinct().size == names.size &&
                        (names.isNotEmpty() || file.extension == "apk" || allowEmptyClasspathJars && file.extension == "jar")) { "dex_unavailable：$file 缺少唯一 DEX 条目" }
                    val declaredSize = names.sumOf { entry ->
                        zip.getEntry(entry).size.also { require(it in 112..MAX_DEX) { "dex_size：DEX 大小不在预算内" } }
                    }
                    require(declaredSize <= MAX_TOTAL - total) { "DEX 输入超过总预算" }
                    val identifyEntry: (String) -> Entry = { entry ->
                        val item = requireNotNull(zip.getEntry(entry))
                        zip.getInputStream(item).use { identify(file, entry, it, item.size, featureSearch) }
                    }
                    names.map(identifyEntry)
                }
                found.forEach { input ->
                    total += input.size
                    require(total <= MAX_TOTAL) { "DEX 输入超过总预算" }
                }
                identities += buildJsonObject {
                    put("path", file.path)
                    put("dex", JsonArray(found.map { input -> buildJsonObject {
                        put("entry", input.entry); put("sha256", input.hash); put("size", input.size)
                    } }))
                }
                found
            }
            require(entries.isNotEmpty()) { "dex_unavailable：输入集合没有可解析 DEX" }
            return DexInputs(entries, JsonArray(identities), stamps).also { it.validateUnchanged() }
        }
    }
}
