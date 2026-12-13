package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Single-owner uptime state. Touches update one display; rules are visited only at business deadlines. */
class TouchIdleTimeline {
    data class Interest(val ruleId: String, val triggerId: String, val config: TouchIdleTriggerSpec, val subscriptionKey: String = "")
    data class Occurrence(val interest: Interest, val baseline: Long, val lastTouch: Long?, val idle: Long,
        val displays: List<String>)
    private class Slot(val display: DeviceDisplay, var time: Long = -1, var sequence: Long = 0,
        var minimum: Long = Long.MAX_VALUE)
    private class Watch(val interest: Interest, var since: Long, var startSequence: Long) {
        var firedSequence = -1L
        var membership: List<Pair<String, Int?>>? = null
    }
    private class Group(val watches: List<Watch>, val slots: List<Slot>)
    private val watches = LinkedHashMap<Pair<String, String>, Watch>()
    private var slots = emptyMap<Int, Slot>()
    // Prepared on topology changes. Avoid boxing high display IDs on every input event.
    private var inputIds = IntArray(0)
    private var inputSlots = emptyArray<Slot>()
    private var lastInputId = -1
    private var lastInputSlot: Slot? = null
    private var displays = emptyList<DeviceDisplay>()
    private var groups = emptyList<Group>()
    private var sequence = 0L
    private var selectedUser: Int? = null
    private var paused = true
    private var topologyValid = false
    var nextDeadline: Long? = null; private set
    val size: Int get() = watches.size
    var unavailable: Set<Pair<String, String>> = emptySet(); private set

    fun configure(interests: List<Interest>, user: Int, now: Long) {
        require(interests.size <= 3200 && interests.map { it.ruleId to it.triggerId }.toSet().size == interests.size)
        interests.forEach { require(it.config.thresholdMillis in 1000L..31_536_000_000L); it.config.displays.validate() }
        if(selectedUser != user) { watches.clear(); slots.values.forEach { it.time = -1; it.sequence = 0 }; selectedUser = user }
        val retained = LinkedHashMap<Pair<String,String>, Watch>()
        interests.forEach { interest ->
            val key = interest.ruleId to interest.triggerId
            retained[key] = watches[key]?.takeIf { it.interest == interest } ?: Watch(interest, now, sequence)
        }
        watches.clear(); watches.putAll(retained)
        regroup(now)
    }
    fun pause() { paused = true; nextDeadline = null }
    fun topology(found: List<DeviceDisplay>, now: Long) {
        require(found.size <= 128 && found.map { it.id }.toSet().size == found.size)
        val logical = found.mapNotNull { it.logicalId }
        require(logical.toSet().size == logical.size)
        displays = found.toList()
        slots = found.filter { it.logicalId != null }.associate { display ->
            val id = requireNotNull(display.logicalId)
            id to (slots[id]?.takeIf { it.display.id == display.id }?.let {
                Slot(display,it.time,it.sequence)
            } ?: Slot(display))
        }
        inputIds = slots.keys.sorted().toIntArray()
        inputSlots = Array(inputIds.size) { slots.getValue(inputIds[it]) }
        lastInputSlot = null
        topologyValid = true; paused = false; regroup(now)
    }
    fun topologyFailed(now: Long) {
        topologyValid = false; paused = true; regroup(now)
    }
    private fun regroup(now: Long) {
        slots.values.forEach { it.minimum = Long.MAX_VALUE }
        val missing = HashSet<Pair<String,String>>()
        groups = watches.values.groupBy { it.interest.config.displays }.mapNotNull { (selection, rows) ->
            val chosen = selection.select(displays)
            val valid = topologyValid && chosen.isNotEmpty() && chosen.all { it.logicalId in slots } &&
                (selection.scope != DisplayScope.SELECTED || chosen.map { it.id }.toSet() == selection.ids)
            val membership = if(valid) chosen.map { it.id to it.logicalId }.sortedBy { it.first } else null
            rows.forEach { row ->
                if(row.membership != membership || row.membership == null) {
                    row.since = now; row.startSequence = sequence; row.firedSequence = -1
                }
                row.membership = membership
                if(!valid) missing += row.interest.ruleId to row.interest.triggerId
            }
            if(!valid) null else {
                val selected = chosen.map { slots.getValue(requireNotNull(it.logicalId)) }
                val minimum = rows.minOf { it.interest.config.thresholdMillis }
                selected.forEach { it.minimum = minOf(it.minimum, minimum) }
                Group(rows, selected)
            }
        }
        unavailable = missing
        recalculate(now, null)
    }
    /**
     * Records every native touch action. Returns true only if the caller must arm an earlier
     * deadline (or the first one). False also covers accepted touches that keep the existing
     * notification: its callback will recheck the exact latest timestamp, without polling.
     */
    fun touch(logicalId: Int, eventTime: Long, now: Long, source: Int, action: Int): Boolean {
        if(source and 2 == 0 || action !in 0..6) return false // 0 DOWN, 1 UP, 2 MOVE, 3 CANCEL, 4 OUTSIDE, 5/6 POINTER
        val slot = if (logicalId == lastInputId && lastInputSlot != null) lastInputSlot!! else {
            val index = inputIds.binarySearch(logicalId)
            if (index < 0) return false
            inputSlots[index].also { lastInputId = logicalId; lastInputSlot = it }
        }
        if(slot.minimum == Long.MAX_VALUE) return false
        val validTime = if(eventTime < 0 || eventTime > now || eventTime < slot.time) now else eventTime
        slot.time = maxOf(slot.time, validTime); slot.sequence = ++sequence
        if(!paused) {
            val candidate = deadline(slot.time, slot.minimum)
            if(nextDeadline == null || candidate < nextDeadline!!) {
                nextDeadline = candidate
                return true
            }
        }
        return false
    }
    fun due(now: Long): List<Occurrence> {
        val found = ArrayList<Occurrence>()
        recalculate(now, found)
        return found
    }
    private fun recalculate(now: Long, output: MutableList<Occurrence>?) {
        nextDeadline = null
        if(paused) return
        groups.forEach { group ->
            val latest = group.slots.maxOf { it.time }
            val observed = group.slots.maxOf { it.sequence }
            group.watches.forEach { row ->
                val episode = maxOf(row.startSequence, observed)
                if(row.firedSequence != episode) {
                    val baseline = maxOf(row.since, latest)
                    val whenDue = deadline(baseline, row.interest.config.thresholdMillis)
                    if(output != null && now >= whenDue) {
                        row.firedSequence = episode
                        output += Occurrence(row.interest, baseline, latest.takeIf { observed > row.startSequence },
                            now - baseline, group.slots.map { it.display.id }.sorted())
                    } else if(nextDeadline == null || whenDue < nextDeadline!!) nextDeadline = whenDue
                }
            }
        }
    }
    fun clear() {
        watches.clear(); slots = emptyMap(); displays = emptyList(); groups = emptyList()
        inputIds = IntArray(0); inputSlots = emptyArray(); lastInputSlot = null; lastInputId = -1
        selectedUser = null; paused = true; topologyValid = false; nextDeadline = null; unavailable = emptySet()
    }
    private fun deadline(start: Long, duration: Long) = if(start > Long.MAX_VALUE - duration) Long.MAX_VALUE else start + duration
}
