package com.hewei.hukori.hook

import com.hewei.hukori.model.ScreenTriggers as S
import java.io.File

/** SurfaceControl modes (not Display.STATE_*). Unknown modes never masquerade as OFF. */
internal object ScreenObservations {
    fun illuminated(mode: Int): Boolean? = when (mode) { 2, 4 -> true; 0, 1, 3 -> false; else -> null }
    fun orientation(old: Int?, next: Int): Pair<Int, Int>? =
        if (old in 0..3 && next in 0..3 && old != next) old!! * 90 to next * 90 else null
    // Output devices only: microphone/input reports must not duplicate the headset event.
    fun headsetKind(type: Int): String? = when (type) { 4, 8 -> "ANALOG"; 0x4000000 -> "USB"; else -> null }
    data class Headset(val type: Int, val address: String, val name: String)
    fun headset(old: Headset?, next: Headset?, test: Boolean, failure: Boolean): Pair<Headset, Boolean>? {
        if (test || failure || (old == null) == (next == null)) return null
        val device = next ?: old ?: return null
        return if (headsetKind(device.type) == null) null else device to (next != null)
    }
}

/** All time is elapsedRealtime milliseconds. No per-second polling and no wall-clock arithmetic. */
internal class ScreenTimeline {
    data class Subscription(val ruleId: String, val triggerId: String, val mode: String, val threshold: Long, val identity: String)
    data class Hit(val subscription: Subscription, val elapsed: Long, val at: Long)
    data class Snapshot(val on: Boolean?, val continuousStart: Long?, val total: Long, val totalStart: Long?, val totalKnown: Boolean, val ready: Boolean)
    private data class Watch(val spec: Subscription, var consumed: Boolean)
    private var on: Boolean? = null
    private var continuousStart: Long? = null
    private var total = 0L
    private var totalStart: Long? = null
    private var totalKnown = false
    private var ready = false
    private val watches = LinkedHashMap<Pair<String, String>, Watch>()
    private var lastTime = 0L
    private fun time(now: Long) { require(now >= lastTime) { "monotonic clock moved backwards" }; lastTime = now }
    fun snapshot() = Snapshot(on, continuousStart, total, totalStart, totalKnown, ready)
    fun baseline(illuminated: Boolean?, now: Long) {
        time(now); on = illuminated; continuousStart = null
    }
    fun bootReady(now: Long, verifiedBootPrefixMillis: Long? = null) {
        time(now)
        if (ready) return
        require(verifiedBootPrefixMillis == null || verifiedBootPrefixMillis in 0..now)
        // Observing BOOT_COMPLETED establishes readiness, not the missing physical-panel history.
        ready = true; totalKnown = on != null && verifiedBootPrefixMillis != null
        total = verifiedBootPrefixMillis ?: 0
        totalStart = now.takeIf { on == true && totalKnown }
    }
    /** A reload gap cannot prove that the panel never cycled. Preserve the prefix, invalidate totals. */
    fun restore(snapshot: Snapshot, now: Long) {
        time(now); on = snapshot.on; total = snapshot.total; ready = snapshot.ready
        totalKnown = false; continuousStart = null; totalStart = null
    }
    fun gap(now: Long) {
        time(now)
        total = totalAt(now); totalStart = null; totalKnown = false; continuousStart = null; on = null
    }
    fun totalAvailable() = ready && totalKnown
    fun continuousAvailable() = on == false || continuousStart != null
    fun readMillis(mode: String, now: Long): Long {
        time(now)
        return when (mode) {
            "CONTINUOUS" -> when (on) {
                false -> 0L
                true -> now - requireNotNull(continuousStart) { "本次亮屏起点未知" }
                null -> error("屏幕状态未知")
            }
            "BOOT_TOTAL" -> { check(totalAvailable()) { "缺少本次开机的完整物理屏幕历史" }; totalAt(now) }
            else -> error("未知亮屏统计范围")
        }
    }
    fun matchesContinuous(seconds: Long, now: Long): Boolean {
        require(seconds >= 0)
        time(now)
        if (on == false) return false
        return readMillis("CONTINUOUS", now) / 1000 >= seconds
    }
    private fun totalAt(now: Long) = total + (totalStart?.let { (now - it).coerceAtLeast(0) } ?: 0)
    private fun progress(spec: Subscription, now: Long): Long? = when (spec.mode) {
        "CONTINUOUS" -> continuousStart?.let { now - it }
        "BOOT_TOTAL" -> if (totalAvailable()) totalAt(now) else null
        else -> null
    }
    fun configure(subscriptions: List<Subscription>, now: Long) {
        time(now)
        val next = LinkedHashMap<Pair<String, String>, Watch>()
        subscriptions.forEach { spec ->
            require(spec.threshold > 0 && spec.mode in S.durationModes)
            val key = spec.ruleId to spec.triggerId
            next[key] = watches[key]?.takeIf { it.spec == spec } ?: Watch(spec, (progress(spec, now) ?: -1) >= spec.threshold)
        }
        watches.clear(); watches.putAll(next)
    }
    fun due(now: Long): List<Hit> {
        time(now)
        if (on != true) return emptyList()
        return watches.values.mapNotNull { watch ->
            val elapsed = progress(watch.spec, now) ?: return@mapNotNull null
            if (watch.consumed || elapsed < watch.spec.threshold) null else {
                watch.consumed = true
                Hit(watch.spec, elapsed, now - (elapsed - watch.spec.threshold))
            }
        }
    }
    fun deadline(now: Long): Long? {
        time(now)
        if (on != true) return null
        return watches.values.filterNot { it.consumed }.mapNotNull { watch ->
            progress(watch.spec, now)?.let { now + (watch.spec.threshold - it).coerceAtLeast(0) }
        }.minOrNull()
    }
    /** Evaluate deadlines before ending an interval, so delayed callbacks cannot lose the crossing. */
    fun panel(illuminated: Boolean?, now: Long): Pair<Boolean?, List<Hit>> {
        time(now)
        if (illuminated == null) { gap(now); return null to emptyList() }
        if (on == illuminated) return null to emptyList()
        val prior = on
        val hits = due(now)
        total = totalAt(now); totalStart = now.takeIf { illuminated && totalAvailable() }
        on = illuminated
        continuousStart = now.takeIf { illuminated && prior == false }
        if (illuminated && prior == false) watches.values.filter { it.spec.mode == "CONTINUOUS" }.forEach { it.consumed = false }
        return (illuminated.takeIf { prior != null }) to hits
    }
}

/** Persistent, per-kernel-boot/per-user consumption. Unknown observation gaps fail closed. */
internal class FirstScreenUnlockGate(private val file: File, private val bootId: String, freshBoot: Boolean) {
    private val consumed = HashSet<Int>()
    @Volatile private var complete = freshBoot
    val startedAtBoot: Boolean
    init {
        require(bootId.matches(Regex("[a-fA-F0-9-]{36}")))
        if (file.exists()) {
            val lines = file.readLines()
            if (lines.firstOrNull() == bootId) {
                consumed += lines.drop(2).map { it.toInt().also { id -> require(id >= 0) } }
                // A classloader restart may have missed an unlock; never turn it into a new first.
                complete = false
            }
        }
        startedAtBoot = complete
        save()
    }
    @Synchronized fun claim(user: Int): Boolean {
        require(user >= 0)
        val first = complete && user !in consumed
        if (consumed.add(user)) save()
        return first
    }
    fun gap() { complete = false }
    fun available() = complete
    @Synchronized fun available(user: Int) = complete || user in consumed
    @Synchronized fun consumed(user: Int) = user in consumed
    private fun save() {
        requireNotNull(file.parentFile).mkdirs()
        val temporary = File(file.parentFile, "${file.name}.new")
        temporary.outputStream().use { stream ->
            stream.write((listOf(bootId, complete.toString()) + consumed.sorted().map(Int::toString)).joinToString("\n").toByteArray())
            stream.fd.sync()
        }
        check(temporary.renameTo(file)) { "无法保存本次开机解锁记录" }
    }
}

/** Exactly one native submission, even though SurfaceControl returns null for void methods. */
internal object PanelModeSubmission {
    fun run(requested: Int, transform: ((Int, (Int) -> Any?) -> Any?)?, invoke: (Int) -> Any?, observed: (Int) -> Unit): Any? {
        val proceed: (Int) -> Any? = { mode -> invoke(mode).also { observed(mode) } }
        return if (transform != null) transform(requested, proceed) else proceed(requested)
    }
}
