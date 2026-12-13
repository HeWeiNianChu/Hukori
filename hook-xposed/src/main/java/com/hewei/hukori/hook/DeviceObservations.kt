package com.hewei.hukori.hook

import com.hewei.hukori.model.DeviceTriggers as D
import kotlinx.serialization.json.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger

/** Immutable values only: Android objects never cross onto the source worker. */
internal object DeviceObservations {
    data class Battery(val level: Int?, val temperatureTenths: Int?, val plugType: Int, val status: Int? = null, val present: Boolean? = null)
    data class Event(val provider: String, val values: Map<String, JsonElement>, val truncated: Boolean = false)
    fun battery(old: Battery?, next: Battery): List<Event> = buildList {
        if (old == null) return@buildList
        if (old.level != null && next.level != null && old.level != next.level)
            add(Event(D.BATTERY_LEVEL, mapOf("oldLevel" to JsonPrimitive(old.level), "level" to JsonPrimitive(next.level))))
        if (old.temperatureTenths != null && next.temperatureTenths != null && old.temperatureTenths != next.temperatureTenths)
            add(Event(D.BATTERY_TEMPERATURE, mapOf("oldTemperatureTenths" to JsonPrimitive(old.temperatureTenths),
                "temperatureTenths" to JsonPrimitive(next.temperatureTenths), "oldTemperature" to JsonPrimitive(old.temperatureTenths / 10.0), "temperature" to JsonPrimitive(next.temperatureTenths / 10.0))))
        transition(D.POWER, old.plugType != 0, next.plugType != 0,
            mapOf("oldPlugType" to JsonPrimitive(old.plugType), "plugType" to JsonPrimitive(next.plugType)))?.let(::add)
    }
    fun transition(provider: String, old: Boolean, next: Boolean, extra: Map<String, JsonElement> = emptyMap()): Event? =
        if (old == next) null else Event(provider, extra + mapOf("previousEnabled" to JsonPrimitive(old), "enabled" to JsonPrimitive(next)))
    fun usbHost(old: Map<String, JsonElement>?, next: Map<String, JsonElement>?, attached: Boolean): Event? {
        val identity = if (attached) { if (old != null || next == null) return null; next }
            else { if (old == null || next != null) return null; old }
        return transition(D.USB, !attached, attached, identity)?.copy(truncated = (identity["metadataTruncated"] as? JsonPrimitive)?.booleanOrNull == true)
    }
    data class ClipItem(val text: String?, val html: String?, val uri: String?, val intent: String? = null)
    data class Clip(val mimeTypes: List<String>, val items: List<ClipItem>) {
        val characters: Int get() = mimeTypes.sumOf { it.length } + items.sumOf { (it.text?.length ?: 0) + (it.html?.length ?: 0) + (it.uri?.length ?: 0) + (it.intent?.length ?: 0) }
    }
    fun clipboard(old: Clip?, next: Clip?, source: String?): Event? {
        if (old == null && next == null) return null
        val all = old?.items.orEmpty() + next?.items.orEmpty()
        var truncated = all.any { listOf(it.text, it.html, it.uri, it.intent).any { value -> (value?.length ?: 0) > 2048 } } ||
            next?.items.orEmpty().size > 16 || next?.mimeTypes.orEmpty().size > 16 || next?.mimeTypes.orEmpty().any { it.length > 2048 } || (source?.length ?: 0) > 256
        var remaining = 8192
        fun text(value: String?): JsonElement {
            if (value == null) return JsonNull
            val take = minOf(value.length, 2048, remaining)
            if (take < value.length) truncated = true
            remaining -= take
            return JsonPrimitive(value.take(take))
        }
        val values = mapOf("contentChanged" to JsonPrimitive(old != next), "cleared" to JsonPrimitive(next == null),
            "text" to text(next?.items?.firstOrNull()?.text), "oldText" to text(old?.items?.firstOrNull()?.text),
            "sourcePackage" to text(source?.take(256)), "itemCount" to JsonPrimitive(next?.items?.size ?: 0),
            "mimeTypes" to JsonArray(next?.mimeTypes.orEmpty().take(16).map { text(it) }),
            "items" to JsonArray(next?.items.orEmpty().take(16).map { JsonObject(mapOf("text" to text(it.text), "html" to text(it.html), "uri" to text(it.uri), "intent" to text(it.intent))) }))
        return Event(D.CLIPBOARD, values, truncated)
    }
}

/** Bounds retained clipboard strings independently of the queue's item-count limit. */
internal class SnapshotBudget(private val limit: Int) {
    private val used = AtomicInteger()
    fun reserve(characters: Int): Boolean {
        require(characters >= 0)
        while (true) {
            val current = used.get()
            if (characters > limit - current) return false
            if (used.compareAndSet(current, current + characters)) return true
        }
    }
    fun release(characters: Int) { used.addAndGet(-characters) }
}

/** Marker is independent of rules/backups. A claimed kernel boot is never replayed after a reload. */
internal class BootOccurrenceGate(private val file: File) {
    @Synchronized fun claim(bootId: String): Boolean {
        require(bootId.matches(Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}"))) { "系统开机标识无效" }
        val id = bootId.lowercase()
        val parent = requireNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs()) { "无法保存开机标识" }
        parent.setReadable(false, false); parent.setWritable(false, false); parent.setExecutable(false, false)
        parent.setReadable(true, true); parent.setWritable(true, true); parent.setExecutable(true, true)
        // A file lock also serializes independent module class loaders during hand-over.
        java.io.RandomAccessFile(File(parent, "${file.name}.lock"), "rw").use { lock -> lock.channel.lock().use {
            if (file.isFile && file.readText().trim() == id) return false
            val temporary = File(parent, "${file.name}.new")
            FileOutputStream(temporary).use { stream -> stream.write(id.toByteArray(Charsets.UTF_8)); stream.fd.sync() }
            temporary.setReadable(false, false); temporary.setWritable(false, false)
            temporary.setReadable(true, true); temporary.setWritable(true, true)
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return true
        } }
    }
}
