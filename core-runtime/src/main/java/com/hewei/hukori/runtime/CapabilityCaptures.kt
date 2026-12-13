package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Draft-owned one-shot capture, not a history. The single deadline cancels; it never queries. */
class CapabilityCaptures(
    private val deadlines: ScheduledExecutorService,
    private val timeoutMillis: Long = TimeUnit.MINUTES.toMillis(5),
    private val clock: () -> Long = System::nanoTime,
    private val validate: (CapabilityCaptureRequest, Int) -> Unit = { _, _ -> },
    private val changed: () -> Unit,
) : AutoCloseable {
    private class Entry(val id: String, val request: CapabilityCaptureRequest, val user: Int,
        val callback: (CapabilityCaptureResult) -> Unit, val ended: () -> Unit, val startedNanos: Long) {
        val targetUser = request.userId.takeIf { it >= 0 } ?: user
        @Volatile var cancelled = false
        @Volatile var invalidReason: String? = null
        var timeout: ScheduledFuture<*>? = null
    }
    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val delivering = HashMap<String, Entry>()
    private var closed = false
    val failures = AtomicLong()
    @Volatile var lastError: String = ""; private set
    private fun failure(error: Throwable) {
        failures.incrementAndGet()
        lastError = (error.message ?: error.javaClass.simpleName).take(256)
    }
    private val callbacks = BoundedEventWorker<Pair<Entry, CapabilityCaptureResult>>(
        "hukori-capture-results", 8, 4L * 1024 * 1024,
        { (entry, result) ->
            try {
                // JSON validation/encoding is off the observed platform thread. The Hook has
                // already copied a bounded, immutable data snapshot, never a live ShortcutInfo.
                if (entry.cancelled) return@BoundedEventWorker
                val checked = try {
                    if (result.status == "CAPTURED") validate(entry.request, entry.user)
                    val shortcut = result.shortcut?.also {
                        require(it.packageName == entry.request.packageName && it.userId == entry.targetUser) { "采集结果不属于所选应用资料" }
                        ShortcutCapabilities.validate(it)
                    }?.copy(profile = entry.request.profile)
                    result.copy(shortcut = shortcut)
                } catch (error: Exception) {
                    failure(error)
                    CapabilityCaptureResult("FAILED", error = (error.message ?: "无法保存此快捷方式").take(512))
                }
                if (!entry.cancelled) entry.callback(entry.invalidReason?.let {
                    CapabilityCaptureResult("CANCELLED", error = it)
                } ?: checked)
            } finally { synchronized(lock) { delivering.remove(entry.id, entry) } }
        }, ::failure,
    )

    fun start(id: String, request: CapabilityCaptureRequest, user: Int,
        callback: (CapabilityCaptureResult) -> Unit, ended: () -> Unit) {
        require(request.kind in setOf("NFC", "PIN") && user >= 0 && request.userId >= -1) { "采集请求或用户无效" }
        if (request.profile.isEmpty()) require(request.userId == -1 || request.userId == user) { "跨资料采集缺少资料身份" }
        else require(request.kind == "PIN" && ApplicationProfileKey.parse(request.profile) != null && request.userId >= 0) { "采集资料身份无效" }
        validate(request, user)
        require(request.kind != "PIN" || request.packageName.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) && request.packageName.length <= 256) { "请选择采集应用" }
        val entry = Entry(id, request, user, callback, ended, clock())
        synchronized(lock) {
            check(!closed && entries.size + delivering.size < 8) { "临时采集数量已达上限" }
            check(!entries.containsKey(id) && !delivering.containsKey(id)) { "采集身份重复" }
            entries[id] = entry
        }
        try {
            val timeout = deadlines.schedule({ complete(listOf(id), CapabilityCaptureResult("TIMEOUT", error = "本次临时采集已到期，请重新开始")) }, timeoutMillis, TimeUnit.MILLISECONDS)
            synchronized(lock) { if (entries[id] === entry) entry.timeout = timeout else timeout.cancel(false) }
            changed()
        } catch (error: Throwable) { cancel(id); throw error }
    }
    fun interested(kind: String, user: Int, pkg: String? = null, capturedNanos: Long = Long.MAX_VALUE, owner: Int = user): List<String> = synchronized(lock) {
        entries.values.filter { it.user == owner && it.targetUser == user && it.request.kind == kind && it.startedNanos <= capturedNanos && (kind != "PIN" || pkg == null || it.request.packageName == pkg) }.map { it.id }
    }
    fun owned(kind: String, user: Int): List<String> = synchronized(lock) { entries.values.filter { it.user == user && it.request.kind == kind }.map { it.id } }
    fun has(kind: String, user: Int): Boolean = synchronized(lock) { entries.values.any { it.user == user && it.request.kind == kind } }
    fun owns(id: String) = synchronized(lock) { entries.containsKey(id) }
    fun complete(ids: List<String>, result: CapabilityCaptureResult) {
        remove(ids, deliver = true).forEach { entry ->
            // Reserve the maximum snapshot cost without serializing on a Hook thread. All eight
            // outstanding owners fit this queue, including callbacks blocked in Binder.
            if (!callbacks.offer(entry to result, ShortcutCapabilities.MAX_BYTES.toLong() + 2048)) {
                synchronized(lock) { delivering.remove(entry.id, entry) }
                failure(IllegalStateException("临时采集结果队列已关闭或超过预算"))
            }
        }
    }
    fun cancel(id: String) {
        synchronized(lock) { (entries[id] ?: delivering[id])?.cancelled = true }
        remove(listOf(id))
    }
    fun cancelUser(user: Int) {
        retire(synchronized(lock) { (entries.values + delivering.values).filter { it.user == user } }, "采集所属用户已切换")
    }
    /** Called by profile lifecycle events, never by a periodic refresh. Platform work is outside the lock. */
    fun revalidate() {
        val pending = synchronized(lock) { (entries.values + delivering.values).toList() }
        pending.forEach { entry ->
            try { validate(entry.request, entry.user) }
            catch (error: Exception) { retire(listOf(entry), (error.message ?: "采集资料已失效").take(512)) }
        }
    }
    private fun retire(pending: List<Entry>, reason: String) {
        pending.forEach { it.invalidReason = reason }
        complete(pending.map { it.id }, CapabilityCaptureResult("CANCELLED", error = reason))
    }
    private fun remove(ids: List<String>, deliver: Boolean = false): List<Entry> {
        val removed = synchronized(lock) {
            ids.mapNotNull(entries::remove).also { if (deliver) it.forEach { entry -> delivering[entry.id] = entry } }
        }
        removed.forEach {
            it.timeout?.cancel(false); it.timeout = null
            try { it.ended() } catch (error: Throwable) { failure(error) }
        }
        if (removed.isNotEmpty()) try { changed() } catch (error: Throwable) { failure(error) }
        return removed
    }
    fun idle() = synchronized(lock) { entries.isEmpty() } && callbacks.idle()
    fun outstanding() = synchronized(lock) { entries.size + delivering.size }
    override fun close() {
        val ids = synchronized(lock) { closed = true; (entries.values + delivering.values).forEach { it.cancelled = true }; entries.keys.toList() }
        remove(ids)
        callbacks.close()
        // The worker still owns any in-flight callback and gates idle/awaitClosed. Queued entries
        // discarded by close must not be retained forever in this bookkeeping map.
        synchronized(lock) { delivering.clear() }
    }
    fun awaitClosed(timeout: Long) = callbacks.awaitClosed(timeout)
}
