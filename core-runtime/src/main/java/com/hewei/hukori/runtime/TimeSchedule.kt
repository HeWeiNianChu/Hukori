package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.time.*
import java.util.PriorityQueue
import kotlin.random.Random

data class TimeOwner(val ruleId: String, val triggerId: String, val configuration: TimeConfiguration) {
    val key get() = ruleId to triggerId
}
data class TimeOccurrence(val owner: TimeOwner, val scheduledAt: Long, val actualAt: Long,
    val date: LocalDate, val index: Int, val count: Int)

object TimePlanner {
    /** Resolve overlap to its first occurrence; a gap has no occurrence, rather than shifting time. */
    fun instant(date: LocalDate, minute: Int, zone: ZoneId): Long? {
        val local = date.atStartOfDay().plusMinutes(minute.toLong())
        val offset = zone.rules.getValidOffsets(local).firstOrNull() ?: return null
        return local.toInstant(offset).toEpochMilli()
    }
    fun minutes(c: TimeConfiguration, date: LocalDate, zone: ZoneId, random: Random, after: Long? = null): List<Int> {
        if(date.dayOfWeek.value !in c.weekdays) return emptyList()
        if(c.provider == TimeTriggers.AT) return listOf(c.start).filter { instant(date,it,zone) != null }
        val end = c.start + c.durationMinutes
        if(c.provider == TimeTriggers.RANDOM) {
            val available = (c.start..end).filter { minute -> instant(date,minute,zone)?.let { after == null || it > after } == true }.toMutableList()
            if(available.size < c.count) return emptyList()
            // Partial Fisher-Yates: exact count, uniform selection without replacement, bounded to 1440 slots.
            repeat(c.count) { i -> val j = random.nextInt(i,available.size); val v = available[i]; available[i] = available[j]; available[j] = v }
            return available.take(c.count).sorted()
        }
        val selected = if(c.mode == "INTERVAL") (c.start..end step c.intervalMinutes).toList()
            else if(c.count == 1) listOf(c.start)
            else (0 until c.count).map { c.start + (it.toLong() * c.durationMinutes / (c.count - 1)).toInt() }
        return selected.filter { instant(date,it,zone) != null }
    }
}

/** Confined to one scheduler worker. Only one deadline per active owner is in the heap. */
class TimeSchedule(private var zone: ZoneId, private val random: Random = Random.Default,
    restored: TimeScheduleState = TimeScheduleState()) {
    private data class Entry(var state: TimePlanState, var at: Long) {
        val key get() = state.ruleId to state.triggerId
    }
    private val restoredPlans = restored.plans.associateBy { it.ruleId to it.triggerId }.toMutableMap()
    private val entries = LinkedHashMap<Pair<String,String>,Entry>()
    private val heap = PriorityQueue<Entry>(compareBy<Entry> { it.at }.thenBy { it.state.ruleId }.thenBy { it.state.triggerId })
    init {
        require(restored.version == 1 && restoredPlans.size == restored.plans.size) { "时间计划状态版本无效或身份重复" }
        restored.plans.forEach { p ->
            val date = LocalDate.parse(p.date)
            val c = p.configuration
            require(p.ruleId.isNotBlank() && p.triggerId.isNotBlank() && p.minutes.isNotEmpty() &&
                p.minutes.size <= 1440 && p.cursor in 0..p.minutes.size && p.skipped >= 0) { "时间计划状态损坏" }
            require(c.provider in TimeTriggers.ids && c.weekdays.isNotEmpty() &&
                c.weekdays == c.weekdays.distinct().sorted() && c.weekdays.all { it in 1..7 } &&
                date.dayOfWeek.value in c.weekdays && c.start in 0..1439 && c.end in 0..1439 &&
                c.count in 1..1440 && c.intervalMinutes in 1..1440 && c.mode in TimeTriggers.modes) { "时间计划配置损坏" }
            require(p.minutes == p.minutes.distinct().sorted()) { "时间计划状态损坏" }
            if (c.provider == TimeTriggers.AT) {
                require(c.count == 1 && c.mode == "COUNT" && c.intervalMinutes == 1 && p.minutes == listOf(c.start))
            } else {
                require(c.start != c.end && c.count <= c.durationMinutes + 1)
                require(p.minutes.all { it in c.start..c.start + c.durationMinutes })
                if (c.provider == TimeTriggers.RANDOM) {
                    require(c.mode == "COUNT" && c.intervalMinutes == 1 && p.minutes.size == c.count)
                } else {
                    require(if (c.mode == "INTERVAL") c.count == 1 else c.intervalMinutes == 1)
                    val nominal = if (c.mode == "INTERVAL") (c.start..c.start + c.durationMinutes step c.intervalMinutes).toSet()
                        else if (c.count == 1) setOf(c.start)
                        else (0 until c.count).map { c.start + (it.toLong() * c.durationMinutes / (c.count - 1)).toInt() }.toSet()
                    // v1 stores civil slots without a zone. Gaps in the original zone may have
                    // removed nominal slots, so validate the subset without redrawing or shifting it.
                    require(p.minutes.all { it in nominal })
                }
            }
        }
    }
    val nextAt: Long? get() = heap.peek()?.at
    val size get() = entries.size
    fun snapshot() = TimeScheduleState(plans = entries.values.map { it.state })
    fun skipped() = entries.values.sumOf { it.state.skipped }
    fun replace(owners: List<TimeOwner>, now: Long): Boolean {
        require(owners.map { it.key }.distinct().size == owners.size)
        if(restoredPlans.isEmpty() && owners.size == entries.size && owners.all { entries[it.key]?.state?.configuration == it.configuration }) return false
        val next = LinkedHashMap<Pair<String,String>,Entry>()
        owners.forEach { owner ->
            val live = entries[owner.key]?.takeIf { it.state.configuration == owner.configuration }
            if(live != null) next[owner.key] = live
            else {
                val old = restoredPlans.remove(owner.key)?.takeIf { it.configuration == owner.configuration }
                next[owner.key] = if(old != null) advance(old, now) else fresh(owner, now)
            }
        }
        entries.clear(); entries.putAll(next); restoredPlans.clear(); rebuild()
        return true
    }
    /** Clock changes/recovery skip expired slots; ordinary rule edits keep already armed deadlines. */
    fun rebase(now: Long, newZone: ZoneId) {
        zone = newZone
        entries.replaceAll { _, entry -> advance(entry.state, now) }; rebuild()
    }
    fun fire(deadline: Long, now: Long): List<TimeOccurrence> {
        if(now < deadline || nextAt != deadline) return emptyList()
        val events = ArrayList<TimeOccurrence>()
        while(heap.peek()?.at == deadline) {
            val e = heap.remove(); val s = e.state
            events += TimeOccurrence(TimeOwner(s.ruleId,s.triggerId,s.configuration),deadline,now,LocalDate.parse(s.date),s.cursor + 1,s.minutes.size)
            val next = advance(s.copy(cursor = s.cursor + 1), now)
            entries[e.key] = next; heap.add(next)
        }
        return events
    }
    private fun rebuild() { heap.clear(); heap.addAll(entries.values) }
    private fun fresh(owner: TimeOwner, now: Long): Entry {
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val start = if(owner.configuration.provider != TimeTriggers.AT && owner.configuration.end < owner.configuration.start) today.minusDays(1) else today
        return findWindow(owner, start, now, 0, true)
    }
    private fun advance(initial: TimePlanState, now: Long): Entry {
        var p = initial
        while(p.cursor < p.minutes.size) {
            val at = TimePlanner.instant(LocalDate.parse(p.date),p.minutes[p.cursor],zone)
            if(at != null && at > now) return Entry(p,at)
            p = p.copy(cursor = p.cursor + 1,skipped = p.skipped + 1)
        }
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val after = maxOf(LocalDate.parse(p.date).plusDays(1),today.minusDays(1))
        return findWindow(TimeOwner(p.ruleId,p.triggerId,p.configuration),after,now,p.skipped,false)
    }
    private fun findWindow(owner: TimeOwner, start: LocalDate, now: Long, skipped: Long, partialRandom: Boolean): Entry {
        // More than a year covers an exceptional civil-time gap without looping indefinitely on corrupt state.
        for(offset in 0..370) {
            val day = start.plusDays(offset.toLong())
            val minutes = TimePlanner.minutes(owner.configuration,day,zone,random,if(partialRandom)now else null)
            val cursor = minutes.indexOfFirst { TimePlanner.instant(day,it,zone)?.let { at -> at > now } == true }
            if(cursor >= 0) return Entry(TimePlanState(owner.ruleId,owner.triggerId,owner.configuration,day.toString(),minutes,cursor,skipped + cursor),TimePlanner.instant(day,minutes[cursor],zone)!!)
        }
        error("未来一年没有有效时间计划")
    }
}
