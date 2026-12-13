package com.hewei.hukori.data

import android.content.Context
import android.graphics.BitmapFactory
import com.hewei.hukori.model.*
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

/** Original, content-addressed images. Durable editor/rule owners and live execution leases are
 * distinct; collection runs only on ownership changes, never from a periodic job. */
class ImageAssetStore internal constructor(private val root: File, private val validate: (File) -> Unit = Companion::validateImage) {
    private val index = File(root, "owners.json")
    private val gate = Any() // pins and working roots only; never disk I/O
    private val disk = Any() // serialized durable writes, acquire and collection
    private val owners = LinkedHashMap<String, Set<String>>()
    private val pins = HashMap<String, Int>()
    private val working = HashMap<String, Set<String>>()
    private val deleting = HashSet<String>()
    private val versions = HashMap<String, Long>()
    private var version = 0L
    private var pinCount = 0
    private val sweepRequested = AtomicBoolean()
    private val sweeping = AtomicBoolean()
    private val sweeper = java.util.concurrent.ThreadPoolExecutor(0,1,15,java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1), { task -> Thread(task,"hukori-image-assets").apply { isDaemon=true } })
    private var indexHealthy = true
    private var loaded = false
    /** Loading belongs to disk operations. Merely pinning a live editor never reads the index. */
    private fun loadIndex() {
        if (loaded) return
        check(root.isDirectory || root.mkdirs())
        if (index.isFile) try {
            require(index.length() <= INDEX_BYTES)
            val decoded = Wire.json.decodeFromString<Map<String, Set<String>>>(index.readText())
            require(decoded.size <= MAX_OWNERS)
            decoded.forEach { (key, refs) -> require(key.length in 1..512 && refs.size <= 2048); refs.forEach(::path) }
            owners.putAll(decoded)
        }
        catch (_: Exception) { indexHealthy = false } // retain files if an ownership index is damaged
        loaded = true
    }
    private fun path(id: String): File { WallpaperAction.assetId(WallpaperAction.ASSET_PREFIX + id); return File(root, "$id.image") }
    private fun persist(next: Map<String, Set<String>>) {
        check(indexHealthy) { "图片引用索引损坏，已保留原图，请先恢复索引" }
        require(next.size <= MAX_OWNERS) { "图片引用数量超过预算" }
        val encoded = Wire.json.encodeToString(next).toByteArray()
        require(encoded.size <= INDEX_BYTES) { "图片引用索引超过预算" }
        val tmp = File.createTempFile("hukori-owners-", ".tmp", root)
        try {
            tmp.outputStream().use { out -> out.write(encoded); out.fd.sync() }
            java.nio.file.Files.move(tmp.toPath(), index.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally { tmp.delete() }
    }
    private fun checkRoot(key: String, references: Set<String>) {
        require(key.length in 1..512 && references.size <= 512)
        references.forEach { check(path(it).isFile) { "原图资源不存在：$it" } }
    }
    fun owner(key: String, references: Set<String>) = synchronized(disk) {
        loadIndex()
        check(indexHealthy) { "图片引用索引损坏，已保留原图，请先恢复索引" }
        checkRoot(key, references)
        if (owners[key].orEmpty() == references) {
            if (references.isEmpty()) versions.remove(key) else versions[key] = ++version
            return@synchronized
        }
        val next = LinkedHashMap(owners)
        if (references.isEmpty()) next.remove(key) else next[key] = references.toSet()
        persist(next)
        owners.clear(); owners.putAll(next)
        if (references.isEmpty()) versions.remove(key) else versions[key] = ++version
        sweepLater()
    }
    /** Keep both versions until the corresponding durable write is confirmed. An uncertain
     * backend/write failure deliberately keeps the union for a later authoritative update. */
    fun stage(changes: Map<String, Set<String>>): () -> Unit = synchronized(disk) {
        if (changes.isEmpty()) return@synchronized { }
        loadIndex()
        check(indexHealthy) { "图片引用索引损坏，已保留原图，请先恢复索引" }
        changes.forEach { (key, refs) -> checkRoot(key, refs) }
        val next = LinkedHashMap(owners)
        changes.forEach { (key, refs) -> (owners[key].orEmpty() + refs).takeIf { it.isNotEmpty() }?.let {
            require(it.size <= 2048) { "未确认的图片引用超过预算" }; next[key] = it
        } }
        if (next != owners) persist(next)
        owners.clear(); owners.putAll(next)
        val ticket = ++version
        // Even a no-op write supersedes an older staged removal/restoration.
        changes.keys.forEach { versions[it] = ticket }
        return@synchronized {
            synchronized(disk) {
                val finished = changes.filterKeys { versions[it] == ticket }
                if (finished.isNotEmpty()) {
                    val after = LinkedHashMap(owners)
                    finished.forEach { (key, refs) -> if (refs.isEmpty()) after.remove(key) else after[key] = refs.toSet() }
                    if (after != owners) persist(after)
                    owners.clear(); owners.putAll(after)
                    finished.forEach { (key, refs) -> if (refs.isEmpty()) versions.remove(key) else versions[key] = ++version }
                    sweepLater()
                }
            }
        }
    }
    fun rule(rule: RuleDefinition) = owner("rule:${rule.id}", WallpaperAction.references(listOf(rule)))
    fun component(value: CapabilityDefinition) = owner("component:${value.key}", WallpaperAction.references(emptyList(), listOf(value)))
    fun draft(key: String, text: String) = owner("draft:$key", WallpaperAction.referencesInText(text))
    /** A system-store clear does not own editor envelopes, notifications or execution pins. */
    fun stageClearStored(): () -> Unit = synchronized(disk) {
        loadIndex()
        stage(owners.keys.filter { it.startsWith("rule:") || it.startsWith("component:") || it.startsWith("draft:legacy:") }
            .associateWith { emptySet<String>() })
    }
    /** Newly imported roots arrive with a lease. Existing roots are protected by their previous
     * draft/rule/clipboard owner, so a working update never waits for the disk collector. */
    fun working(key: String, references: Set<String>) {
        val removed = synchronized(gate) {
            require(key.length in 1..512 && references.size <= 2048 && (key in working || working.size < 2048))
            check(references.none { it in deleting }) { "原图已开始回收，请重新选择图片" }
            val old = working[key].orEmpty()
            if (references.isEmpty()) working.remove(key) else working[key] = references.toSet()
            (old - references).isNotEmpty()
        }
        if (removed) sweepLater()
    }
    fun endDraft(key: String) {
        working(key, emptySet())
        owner("draft:$key", emptySet())
    }
    private fun sweepLater() {
        sweepRequested.set(true)
        if (!sweeping.compareAndSet(false, true)) return
        sweeper.execute {
            try { while (sweepRequested.getAndSet(false)) synchronized(disk) { collect() } }
            finally { sweeping.set(false); if (sweepRequested.get()) sweepLater() }
        }
    }
    fun releaseLater(lease: Lease) { lease.close() }
    /** Full authoritative reconciliation is optional; uncertain/offline state never deletes data. */
    fun reconcileRules(rules: List<RuleDefinition>, components: List<CapabilityDefinition>) = synchronized(disk) {
        loadIndex()
        val updated = LinkedHashMap(owners.filterKeys { !it.startsWith("rule:") && !it.startsWith("component:") })
        rules.forEach { val refs = WallpaperAction.references(listOf(it)); if (refs.isNotEmpty()) updated["rule:${it.id}"] = refs }
        components.forEach { val refs = WallpaperAction.references(emptyList(), listOf(it)); if (refs.isNotEmpty()) updated["component:${it.key}"] = refs }
        updated.forEach { (key, refs) -> checkRoot(key, refs) }
        persist(updated)
        (versions.keys + owners.keys + updated.keys).forEach { if (it in updated) versions[it] = ++version else versions.remove(it) }
        owners.clear(); owners.putAll(updated); sweepLater()
    }
    private fun collect() {
        loadIndex()
        if (!indexHealthy) return
        val durable = owners.values.flatten().toHashSet()
        root.listFiles()?.filter { it.name.endsWith(".image") }?.forEach { file ->
            val id = file.name.removeSuffix(".image")
            val remove = synchronized(gate) {
                if (id in durable || id in pins || working.values.any { id in it }) false
                else { deleting += id; true }
            }
            if (remove) try { file.delete() } finally { synchronized(gate) { deleting -= id } }
        }
    }
    internal fun collectUnused() = synchronized(disk) { collect() }
    class Lease internal constructor(val file: File, private val release: () -> Unit) : AutoCloseable {
        private val ended = AtomicBoolean()
        override fun close() { if (ended.compareAndSet(false, true)) release() }
    }
    fun acquire(id: String): Lease = synchronized(disk) {
        loadIndex()
        val file = path(id); check(file.isFile && file.length() in 1..WallpaperAction.MAX_BYTES.toLong()) { "壁纸原图不存在或已损坏" }
        synchronized(gate) {
            require(pinCount < 8192) { "在用原图租约过多" }
            pins[id] = (pins[id] ?: 0) + 1; pinCount++
        }
        Lease(file) {
            synchronized(gate) {
                val count = pins.getValue(id) - 1
                if (count == 0) pins.remove(id) else pins[id] = count
                pinCount--
            }
            sweepLater()
        }
    }
    fun import(input: InputStream): Pair<String, Lease> {
        synchronized(disk) { loadIndex() }
        val temporary = File.createTempFile("hukori-image-", ".tmp", root)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            temporary.outputStream().use { output ->
                val bytes = ByteArray(32 * 1024); var size = 0L
                while (true) { val n = input.read(bytes); if (n < 0) break; size += n; require(size <= WallpaperAction.MAX_BYTES) { "壁纸原图超过 16 MiB" }; digest.update(bytes, 0, n); output.write(bytes, 0, n) }
                require(size > 0) { "图片为空" }; output.fd.sync()
            }
            validate(temporary)
            val id = digest.digest().joinToString("") { "%02x".format(it) }
            return synchronized(disk) {
                synchronized(gate) { require(pinCount < 8192) { "在用原图租约过多" } }
                val file = path(id)
                if (!file.exists()) {
                    val files = root.listFiles().orEmpty().filter { it.name.endsWith(".image") }
                    require(files.size < MAX_ASSETS && files.sumOf { it.length() } + temporary.length() <= 1024L * 1024 * 1024) { "原图资源已达到数量 / 1 GiB 预算" }
                    java.nio.file.Files.move(temporary.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                }
                id to acquire(id)
            }
        } finally { temporary.delete() }
    }
    fun export(ids: Set<String>): List<ImageAsset> = ids.sorted().map { id -> acquire(id).use { lease ->
        val bytes = lease.file.readBytes(); require(WallpaperAction.hash(bytes) == id) { "壁纸原图校验失败" }
        ImageAsset(id, Base64.getEncoder().encodeToString(bytes))
    } }
    fun importAssets(assets: List<ImageAsset>): AutoCloseable {
        val leases = ArrayList<Lease>()
        try { assets.forEach { asset ->
            val bytes = WallpaperAction.decodeAsset(asset)
            val (id, lease) = bytes.inputStream().use(::import)
            leases += lease; check(id == asset.sha256)
        } } catch (t: Throwable) { leases.asReversed().forEach { it.close() }; throw t }
        return AutoCloseable { leases.asReversed().forEach { it.close() } }
    }
    companion object {
        private const val INDEX_BYTES = 8 * 1024 * 1024
        private const val MAX_ASSETS = 8192
        private const val MAX_OWNERS = 16384
        private val instances = HashMap<String, ImageAssetStore>()
        fun get(context: Context): ImageAssetStore = synchronized(instances) {
            val app = context.applicationContext
            instances.getOrPut(app.filesDir.absolutePath) { ImageAssetStore(File(app.filesDir, "wallpaper-assets")) }
        }
        fun validateImage(file: File) {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, options)
            require(options.outWidth in 1..WallpaperAction.MAX_SIDE && options.outHeight in 1..WallpaperAction.MAX_SIDE &&
                options.outWidth.toLong() * options.outHeight <= WallpaperAction.MAX_PIXELS) { "图片无法解码或超过 16384 边长 / 64 MP 限制" }
        }
    }
}
