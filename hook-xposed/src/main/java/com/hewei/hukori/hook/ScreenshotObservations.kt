package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import java.lang.ref.WeakReference
import java.util.UUID

/** Only immutable scalars survive an original callback. No system bitmap/Activity is retained. */
internal data class ScreenshotSnapshot(val packageName: String? = null, val type: String = "UNKNOWN", val displayId: Int? = null,
    val width: Int? = null, val height: Int? = null, val captureTime: Long? = null)
internal data class ScreenshotStamp(val generation: Long, val user: Int, val revision: Long)
internal data class ScreenshotCapture(val stamp: ScreenshotStamp, val snapshot: ScreenshotSnapshot)
internal data class ScreenshotSaved(val uri: String?, val fileName: String?, val timestamp: Long?, val published: Boolean)

/** Timers expire a single abandoned operation. They never inspect system state or reschedule. */
internal class ScreenshotObservations(
    private val deadline: (Long, () -> Unit) -> AutoCloseable,
    private val emit: (TriggerEvent, Long) -> Unit,
    private val overflow: () -> Unit,
    private val capacity: Int = 128,
    private val timeoutMillis: Long = 120_000,
    private val expired: () -> Unit = overflow,
) : AutoCloseable {
    private data class Pending(val capture: ScreenshotCapture, val reference: WeakReference<Any>? = null, var timer: AutoCloseable? = null)
    private val exports = LinkedHashMap<String, Pending>()
    private val workers = ArrayList<Pending>()
    private val delivered = object : LinkedHashMap<String, Boolean>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 512
    }
    private var generation = 0L
    private var current: ScreenshotStamp? = null
    @Synchronized fun update(user: Int, revision: Long, enabled: Boolean) {
        current?.takeIf { enabled && it.user == user }?.let {
            // Rule publication changes command admission, not this source's in-flight saves.
            current = it.copy(revision = revision)
            return
        }
        generation++
        current = null
        (exports.values + workers).forEach { it.timer?.close() }
        exports.clear(); workers.clear(); delivered.clear()
        if (enabled) current = ScreenshotStamp(generation, user, revision)
    }
    @Synchronized fun capture(snapshot: ScreenshotSnapshot, owner: Int? = null): ScreenshotCapture? = current?.let {
        if (owner != null && owner >= 0 && owner != it.user) null else ScreenshotCapture(it, snapshot)
    }
    @Synchronized fun ownedBy(user: Int) = current?.user == user
    @Synchronized fun valid(capture: ScreenshotCapture) = current?.let {
        capture.stamp.generation == it.generation && capture.stamp.user == it.user
    } == true
    @Synchronized fun requested(capture: ScreenshotCapture) {
        if (valid(capture)) publish(capture, "REQUESTED", UUID.randomUUID().toString(), null)
    }
    @Synchronized fun workerCreated(worker: Any, capture: ScreenshotCapture) {
        if (!valid(capture)) return
        workers.removeAll { if (it.reference?.get() == null) { it.timer?.close(); true } else false }
        if (workers.any { it.reference?.get() === worker }) return
        if (workers.size + exports.size >= capacity) { overflow(); return }
        val pending = Pending(capture, WeakReference(worker)); workers += pending
        try { pending.timer = deadline(timeoutMillis) { synchronized(this) { if (workers.remove(pending)) expired() } } }
        catch (error: Throwable) { workers.remove(pending); throw error }
    }
    @Synchronized fun takeWorker(worker: Any): ScreenshotCapture? {
        val pending = workers.firstOrNull { it.reference?.get() === worker } ?: return null
        workers.remove(pending); pending.timer?.close()
        return pending.capture.takeIf(::valid)
    }
    @Synchronized fun exportCreated(id: String, capture: ScreenshotCapture) {
        if (!valid(capture) || id.length !in 1..128 || id in exports) return
        if (workers.size + exports.size >= capacity) { overflow(); return }
        val pending = Pending(capture); exports[id] = pending
        try { pending.timer = deadline(timeoutMillis) { synchronized(this) { if (exports[id] === pending) { exports.remove(id); expired() } } } }
        catch (error: Throwable) { exports.remove(id); throw error }
    }
    @Synchronized fun completed(id: String, result: ScreenshotSaved?) {
        val pending = exports.remove(id) ?: return
        pending.timer?.close()
        if (!valid(pending.capture) || result?.published != true || result.uri?.startsWith("content://") != true) return
        val key = "$id:${result.uri}"
        if (delivered.put(key, true) != null) return
        publish(pending.capture, "SAVED", id, result)
    }
    private fun publish(capture: ScreenshotCapture, stage: String, id: String, saved: ScreenshotSaved?) {
        val data = capture.snapshot
        fun string(value: String?, max: Int = 256): JsonElement = value?.takeIf { it.length in 1..max }?.let(::JsonPrimitive) ?: JsonNull
        fun number(value: Number?): JsonElement = value?.takeIf { it.toLong() >= 0 }?.let(::JsonPrimitive) ?: JsonNull
        val values = mapOf("stage" to JsonPrimitive(stage), "screenshotType" to JsonPrimitive(data.type),
            "packageName" to string(data.packageName), "displayId" to number(data.displayId),
            "screenshotUri" to string(saved?.uri, 2048), "fileName" to string(saved?.fileName),
            "width" to number(if(saved == null) null else data.width), "height" to number(if(saved == null) null else data.height),
            "captureTime" to number(saved?.timestamp ?: data.captureTime), "requestId" to if(saved == null) JsonNull else string(id))
        val event = TriggerEvent(provider = ScreenshotTriggers.ID, userId = capture.stamp.user, values = values)
        if (ScreenshotTriggers.validEvent(event)) emit(event, capture.stamp.revision) else overflow()
    }
    @Synchronized fun retained() = exports.size + workers.size
    @Synchronized override fun close() { update(0, 0, false) }
}
