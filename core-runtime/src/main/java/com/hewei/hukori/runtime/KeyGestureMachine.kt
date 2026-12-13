package com.hewei.hukori.runtime

import com.hewei.hukori.model.*

/** Pure, event-time recognizer. The owner serializes feed/deadline/configuration calls. */
class KeyGestureMachine(private val deliver: (Match) -> Boolean) {
    data class Subscription(val ruleId: String, val triggerId: String, val provider: String, val config: KeyTriggerConfiguration) {
        val fingerprint = KeyTriggers.fingerprint(config)
        val rank = config.steps.size * 100 + config.steps.sumOf { it.members.size } * 10 + when (config.gesture) {
            KeyGesture.DOWN -> 0; KeyGesture.UP -> 1; KeyGesture.SINGLE -> 2; KeyGesture.DOUBLE -> 3; KeyGesture.LONG -> 4
        }
        val stepTokens = config.steps.map { step -> step.members.map { it.button.token }.toIntArray() }
        val tokens = config.steps.flatMap { it.members }.map { it.button.token }.toSet()
    }
    data class Input(val token: Int, val down: Boolean, val time: Long, val stroke: Long, val deviceId: Int = 0,
        val displayId: Int = 0, val internal: Boolean = true, val descriptor: String = "internal", val repeat: Boolean = false,
        val canceled: Boolean = false, val interactive: Boolean = true, val unlocked: Boolean = true,
        val sourceMouse: Boolean = token and 0x10000 != 0, val alternativeToken: Int = 0) {
        val mouse get() = sourceMouse
    }
    data class Match(val subscription: Subscription, val strokes: Set<Long>, val deviceIds: List<Int>, val displayId: Int,
        val startedAt: Long, val at: Long, val durationMs: Long, val token: Int, val triggerIds: List<String> = emptyList())
    data class Claim(val strokes: Set<Long>, val until: Long?, val windowChange: KeyWindowChange)
    data class Snapshot(val lanes: Int, val trials: Int, val pending: Int, val pressed: Int, val nextDeadline: Long?)
    private data class LaneKey(val row: Int, val display: Int, val device: Int)
    private class Trial(var startedAt: Long) {
        var step = 0
        var second = false
        var expires: Long? = null
        var completedAt: Long? = null
        var drain = false
        val keys = LinkedHashMap<Int, Input>()
        val history = LinkedHashMap<Long, Input>()
        fun strokes(): Set<Long> = history.keys + keys.values.map { it.stroke }
    }
    private class Lane(var key: LaneKey, var subscription: Subscription) {
        val pressed = HashMap<Int, Input>()
        val trials = ArrayList<Trial>()
        var keyboardDevice: Int? = null
        var mouseDevice: Int? = null
    }
    private data class Pending(val match: Match)
    private var rows = emptyList<Subscription>()
    private data class Audience(val subscription: Subscription, val triggerIds: List<String>)
    private val audiences=java.util.IdentityHashMap<Subscription,List<Audience>>()
    private val lanePool=java.util.ArrayDeque<Lane>()
    private val trialPool=java.util.ArrayDeque<Trial>()
    private var sequenceRows=IntArray(0)
    private var maxComplexRank=-1
    private var index = emptyMap<Int, IntArray>()
    private val lanes = LinkedHashMap<LaneKey, Lane>()
    private var recentLanes = arrayOfNulls<Lane>(0)
    private val pending = ArrayList<Pending>()
    private val winners = HashMap<Long, Int>()
    private var now = 0L
    private var earliestExpiry = Long.MAX_VALUE
    private var expiryDirty = false
    var overflows = 0L; private set
    var rejected = 0L; private set
    var delivered = 0L; private set
    private val proposals = ArrayList<Match>()
    private val retainedStrokes=HashSet<Long>()
    fun configure(subscriptions: List<Subscription>) {
        require(subscriptions.size <= 1024) { "按键触发订阅超过 1024 项" }
        clear()
        val groups=subscriptions.groupBy {it.provider to it.fingerprint}
        rows=groups.values.map{it.first()}
        recentLanes=arrayOfNulls(rows.size)
        audiences.clear();groups.values.forEach { group ->
            audiences[group.first()] = group.groupBy { it.ruleId }.values.map { Audience(it.first(), it.map { row -> row.triggerId }) }
        }
        sequenceRows=rows.indices.filter { rows[it].provider==KeyTriggers.SEQUENCE }.toIntArray()
        maxComplexRank=rows.filter{it.config.conflict==KeyConflict.COMPLEX_FIRST}.maxOfOrNull{it.rank} ?: -1
        index = buildMap<Int, MutableList<Int>> { rows.forEachIndexed { i, row -> row.tokens.forEach { getOrPut(it) { ArrayList() }.add(i) } } }
            .mapValues { it.value.toIntArray() }
    }
    fun interested(token: Int): Boolean = token in index || sequenceRows.isNotEmpty() && lanes.isNotEmpty()
    fun clear() { lanes.clear();recentLanes.fill(null);pending.clear(); winners.clear(); proposals.clear(); retainedStrokes.clear(); lanePool.clear(); trialPool.clear(); now = 0;earliestExpiry=Long.MAX_VALUE;expiryDirty=false }
    fun cancelDevice(deviceId: Int): Set<Long> {
        val strokes = lanes.values.flatMap { lane -> lane.pressed.values.filter { it.deviceId == deviceId }.map { it.stroke } +
            lane.trials.flatMap { it.history.values + it.keys.values }.filter { it.deviceId == deviceId }.map { it.stroke } }.toSet()
        cancel(strokes)
        return strokes
    }
    fun cancel(strokes: Set<Long>) {
        if (strokes.isEmpty()) return
        lanes.values.forEach { lane ->
            val trials=lane.trials.iterator()
            while(trials.hasNext()){val trial=trials.next();if(trial.history.keys.any(strokes::contains) || trial.keys.values.any{it.stroke in strokes}){trials.remove();releaseTrial(trial)}}
            lane.pressed.entries.removeAll { it.value.stroke in strokes }
        }
        pending.removeAll { it.match.strokes.any { stroke -> stroke in strokes } }
        winners.keys.removeAll(strokes); prune()
    }
    /** Drag/focus cancellation discards pending occurrences rather than making singles win. */
    fun cancelDisplay(displayId: Int) {
        val iterator=lanes.values.iterator()
        while(iterator.hasNext()){val lane=iterator.next();if(lane.key.display==displayId){iterator.remove();releaseLane(lane)}}
        pending.removeAll { it.match.displayId == displayId }; prune()
    }
    fun restrictScreen(interactive:Boolean,unlocked:Boolean) {
        fun allows(row:Subscription)=when(row.config.screen){KeyScreen.ANY->true;KeyScreen.ON->interactive;KeyScreen.UNLOCKED->interactive && unlocked}
        val iterator=lanes.values.iterator()
        while(iterator.hasNext()){val lane=iterator.next();if(!allows(lane.subscription)){iterator.remove();releaseLane(lane)}}
        pending.removeAll{!allows(it.match.subscription)};prune()
    }
    fun feed(input: Input) {
        begin(input.time)
        accept(input)
        finish(input.time)
    }
    /** One native mouse frame can change several buttons; arbitrate only after all transitions. */
    fun feedBatch(inputs: List<Input>) {
        if(inputs.isEmpty())return
        val time=inputs.first().time
        require(inputs.all{it.time==time})
        begin(time)
        inputs.forEach(::accept)
        finish(time)
    }
    private fun begin(time:Long) {
        advance(time, inclusive = false)
        now = maxOf(now, time)
    }
    private fun accept(input: Input) {
        require(input.time >= 0 && input.stroke > 0)
        // Original event time, never processing uptime, decides gesture boundaries.
        index[input.token]?.forEach { acceptRow(it,input) }
        // Only sequences need unrelated key-down events to reject a waiting next step.
        // Chord/single subscriptions already have a complete token index.
        if(input.down && !input.repeat) sequenceRows.forEach { row ->
            if(input.token !in rows[row].tokens && input.alternativeToken !in rows[row].tokens) acceptRow(row,input)
        }
    }
    private fun acceptRow(rowIndex:Int,input:Input) {
            val row = rows[rowIndex]
            val device = device(row.config, input) ?: return
            val recent=recentLanes[rowIndex]?.takeIf{it.key.display==input.displayId && it.key.device==device}
            val key = recent?.key ?: LaneKey(rowIndex, input.displayId, device)
            if (!applies(row.config, input)) {
                lanes.remove(key)?.let(::releaseLane); pending.removeAll { it.match.subscription === row && it.match.displayId == input.displayId }; return
            }
            val existing = recent ?: lanes[key]
            if (existing == null && (!input.down || input.repeat || input.canceled || input.token !in row.tokens)) return
            val lane = existing ?: run {
                if (lanes.size >= MAX_LANES) { overflows++; return }
                (lanePool.pollFirst()?.apply { this.key=key;this.subscription=row } ?: Lane(key,row)).also { lanes[key] = it }
            }
            recentLanes[rowIndex]=lane
            if (row.config.deviceMode == KeyDeviceMode.KEYBOARD_MOUSE) {
                val physical = if (input.internal && !input.mouse) -1 else input.deviceId
                val bound = if (input.mouse) lane.mouseDevice else lane.keyboardDevice
                if (bound != null && bound != physical) return
                if (input.mouse) lane.mouseDevice = physical else lane.keyboardDevice = physical
            }
            if (input.canceled) {
                val ids = lane.pressed[input.token]?.let { setOf(it.stroke) }.orEmpty()
                val trials=lane.trials.iterator()
                while(trials.hasNext()){val trial=trials.next();if(trial.history.keys.any(ids::contains) || trial.keys.values.any{it.stroke in ids}){trials.remove();releaseTrial(trial)}}
                lane.pressed.remove(input.token)
                pending.removeAll { it.match.strokes.any(ids::contains) }
                return
            }
            if (input.repeat || input.down && lane.pressed.containsKey(input.token)) return
            if (!input.down && lane.pressed[input.token]?.stroke != input.stroke) return
            if (input.down && input.token in row.tokens) lane.pressed[input.token] = input
            val iterator = lane.trials.iterator()
            while (iterator.hasNext()) {
                val trial=iterator.next()
                if (!feedTrial(lane,trial,input)) {iterator.remove();releaseTrial(trial)}
            }
            if (input.down && input.token in row.stepTokens.first() &&
                lane.trials.none { it.step == 0 }) {
                if (lane.trials.size < KeyTriggers.MAX_STEPS + 2) {
                    val trial = trialPool.pollFirst()?.apply{startedAt=input.time} ?: Trial(input.time)
                    lane.trials.add(trial)
                    if (!feedTrial(lane, trial, input)) {lane.trials.remove(trial);releaseTrial(trial)}
                } else overflows++
            }
            if (!input.down) lane.pressed.remove(input.token)
    }
    private fun finish(time:Long) {
        arbitrate()
        // An input exactly at a deadline is considered before its timeout; a complete long hold
        // at the boundary still wins over a pending click through the configured competing trial.
        advance(time, inclusive = true)
        prune()
    }
    private fun applies(c: KeyTriggerConfiguration, input: Input) = when(c.screen) {
        KeyScreen.ANY -> true; KeyScreen.ON -> input.interactive; KeyScreen.UNLOCKED -> input.interactive && input.unlocked
    }
    private fun device(c: KeyTriggerConfiguration, input: Input): Int? {
        val selected = if(c.deviceMode==KeyDeviceMode.SAME_DEVICE) "" else if (input.mouse) c.mouseDevice else c.keyboardDevice
        if (selected.isNotBlank() && selected != input.descriptor && !(selected == "internal" && input.internal && !input.mouse)) return null
        return if (c.deviceMode == KeyDeviceMode.KEYBOARD_MOUSE) Int.MIN_VALUE else if (input.internal && !input.mouse) -1 else input.deviceId
    }
    private fun feedTrial(lane: Lane, t: Trial, input: Input): Boolean {
        val c = lane.subscription.config
        val step = c.steps[t.step]
        val tokens = lane.subscription.stepTokens[t.step]
        if (t.drain) return t.keys.values.any { it.stroke != input.stroke && lane.pressed[it.token]?.stroke == it.stroke }
        if (input.down) {
            if (input.token !in tokens) return if (lane.subscription.provider == KeyTriggers.SEQUENCE && t.keys.isEmpty()) false else true
            if (t.completedAt != null) return t.keys[input.token]?.stroke == input.stroke
            if (t.keys.isEmpty()) {
                // Prefixes can remain held across successive clicks. Simultaneous members must
                // all belong to the configured event-time window.
                for(token in tokens)lane.pressed[token]?.let{t.keys[token]=it}
                val assembly=if(step.mode==KeyChordMode.SIMULTANEOUS && tokens.size>1)t.keys.values.minOf {it.time}+c.simultaneousMs else null
                if(assembly!=null)expires(t,minOf(t.expires ?: Long.MAX_VALUE,assembly))
            } else t.keys[input.token] = requireNotNull(lane.pressed[input.token])
            if (t.keys.size != tokens.size) return true
            // Mouse BACK/FORWARD also expose their Android KeyCode alias. One physical press
            // cannot satisfy two members of a combination by using both names.
            if(t.keys.values.any {a->t.keys.values.any {b->a.token!=b.token && a.stroke==b.stroke}})return false
            var first=Long.MAX_VALUE;var last=0L
            for(press in t.keys.values){first=minOf(first,press.time);last=maxOf(last,press.time)}
            if (step.mode == KeyChordMode.SIMULTANEOUS && last-first > c.simultaneousMs) return false
            if (step.mode == KeyChordMode.HELD_PREFIX && tokens.size > 1 &&
                last>t.keys.getValue(tokens.last()).time ) return false
            if (step.mode == KeyChordMode.HELD_PREFIX && input.token != tokens.last()) return false
            t.completedAt = input.time; expires(t,null)
            if (lane.subscription.provider != KeyTriggers.SEQUENCE) when(c.gesture) {
                KeyGesture.DOWN -> { propose(lane,t,input.time,input.token); t.drain = true }
                KeyGesture.LONG -> expires(t,input.time + c.longMs)
                else -> Unit
            }
            return true
        }
        if (input.token !in t.keys || t.keys[input.token]?.stroke != input.stroke) return true
        if (t.completedAt == null) return false
        if (c.gesture == KeyGesture.LONG && lane.subscription.provider != KeyTriggers.SEQUENCE &&
            t.expires?.let { input.time >= it } == true) {
            propose(lane,t,requireNotNull(t.expires),input.token); t.drain = true; expires(t,null)
            return t.keys.values.any { it.stroke != input.stroke && lane.pressed[it.token]?.stroke == it.stroke }
        }
        if (c.gesture == KeyGesture.LONG && lane.subscription.provider != KeyTriggers.SEQUENCE) return false
        if (step.mode == KeyChordMode.HELD_PREFIX && input.token != tokens.last()) return false
        val release = if (step.mode == KeyChordMode.HELD_PREFIX) input.token == tokens.last()
            else t.keys.values.none { it.stroke != input.stroke && lane.pressed[it.token]?.stroke == it.stroke }
        if (!release) return true
        t.keys.values.forEach { t.history[it.stroke] = it }
        if (lane.subscription.provider == KeyTriggers.SEQUENCE) {
            if (t.step == c.steps.lastIndex) { propose(lane,t,input.time,input.token); return false }
            t.step++; t.keys.clear(); t.completedAt = null; expires(t,input.time + c.sequenceMs)
            return true
        }
        when(c.gesture) {
            KeyGesture.DOUBLE -> if (!t.second) {
                t.second = true; t.keys.clear(); t.completedAt = null; expires(t,input.time + c.doubleMs); return true
            } else propose(lane,t,input.time,input.token)
            KeyGesture.UP, KeyGesture.SINGLE -> propose(lane,t,input.time,input.token)
            KeyGesture.LONG, KeyGesture.DOWN -> Unit
        }
        return false
    }
    private fun propose(lane: Lane, t: Trial, at: Long, token: Int) {
        val strokes=LinkedHashSet<Long>();val devices=ArrayList<Int>(2);var started=Long.MAX_VALUE
        fun add(press:Input){
            strokes.add(press.stroke)
            if(press.deviceId !in devices)devices.add(press.deviceId)
            started=minOf(started,press.time)
        }
        t.history.values.forEach(::add);t.keys.values.forEach(::add)
        proposals.add(Match(lane.subscription,strokes,devices,lane.key.display,started,at,
            (at-requireNotNull(t.completedAt)).coerceAtLeast(0),token))
    }
    fun deadline(at: Long) { advance(at, inclusive = true); prune() }
    private fun advance(at: Long, inclusive: Boolean) {
        if(earliestExpiry>at || !inclusive && earliestExpiry==at){now=maxOf(now,at);arbitrate();return}
        fun due(time: Long?) = time != null && (time < at || inclusive && time == at)
        lanes.values.forEach { lane ->
            val iterator = lane.trials.iterator()
            while (iterator.hasNext()) {
                val t = iterator.next()
                if (!due(t.expires)) continue
                if (t.completedAt != null && !t.drain && lane.subscription.config.gesture == KeyGesture.LONG &&
                    lane.subscription.provider != KeyTriggers.SEQUENCE && t.keys.all { (token, press) -> lane.pressed[token]?.stroke == press.stroke }) {
                    propose(lane,t,requireNotNull(t.expires), t.keys.keys.last()); t.drain = true; expires(t,null)
                } else {iterator.remove();releaseTrial(t)}
            }
        }
        now = maxOf(now, at)
        refreshExpiry()
        arbitrate()
    }
    private fun overlaps(a: Set<Long>, b: Set<Long>) = a.any(b::contains)
    private fun arbitrate() {
        if(proposals.isEmpty() && pending.isEmpty())return
        proposals.forEach { pending.add(Pending(it)) }; proposals.clear()
        pending.sortByDescending { it.match.subscription.rank }
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val match = iterator.next().match
            val row = match.subscription
            val independent = row.config.conflict == KeyConflict.INDEPENDENT
            if (!independent && match.strokes.any { (winners[it] ?: -1) > row.rank }) { iterator.remove(); continue }
            val blocked = !independent && row.rank<maxComplexRank && lanes.values.any { lane ->
                lane.subscription.config.conflict == KeyConflict.COMPLEX_FIRST && lane.subscription.rank > row.rank &&
                    lane.key.display == match.displayId && lane.trials.any { !it.drain &&
                        (it.history.keys.any(match.strokes::contains) || it.keys.values.any{press->press.stroke in match.strokes}) }
            }
            if (blocked) continue
            iterator.remove()
            var accepted=false
            audiences.getValue(row).forEach { audience ->
                if(deliver(match.copy(subscription=audience.subscription,triggerIds=audience.triggerIds))) {delivered++;accepted=true} else rejected++
            }
            if (accepted) {
                if (!independent) match.strokes.forEach { winners[it] = maxOf(winners[it] ?: -1, row.rank) }
            }
        }
        if (pending.size > MAX_PENDING) { overflows++; pending.clear() }
    }
    /** Capture ownership is separate from recognition. Expiry is a single deadline, never a tick. */
    fun claims(): List<Claim> = buildList {
        lanes.values.forEach { lane -> if (lane.subscription.config.intercept) lane.trials.filter { !it.drain }.forEach { t ->
            val c = lane.subscription.config
            val prefix = c.steps[t.step].mode == KeyChordMode.HELD_PREFIX && t.completedAt == null
            val limit = if (prefix) t.keys.values.minOfOrNull { it.time }?.plus(c.prefixWaitMs) else null
            add(Claim(t.strokes(), listOfNotNull(t.expires,limit,t.startedAt + KeyTriggers.MAX_CAPTURE_MS).minOrNull(), c.windowChange))
        } }
        pending.filter { it.match.subscription.config.intercept }.forEach { add(Claim(it.match.strokes, it.match.startedAt + KeyTriggers.MAX_CAPTURE_MS, it.match.subscription.config.windowChange)) }
    }
    fun nextDeadline(): Long? {
        if(expiryDirty)refreshExpiry()
        return earliestExpiry.takeIf{it!=Long.MAX_VALUE}
    }
    private fun expires(trial:Trial,at:Long?){
        if(trial.expires==at)return
        if(trial.expires==earliestExpiry)expiryDirty=true
        trial.expires=at
        if(at!=null && at<earliestExpiry)earliestExpiry=at
    }
    private fun refreshExpiry(){
        earliestExpiry=Long.MAX_VALUE
        lanes.values.forEach{lane->lane.trials.forEach{trial->trial.expires?.let{if(it<earliestExpiry)earliestExpiry=it}}}
        expiryDirty=false
    }
    fun snapshot() = Snapshot(lanes.size,lanes.values.sumOf { it.trials.size },pending.size,lanes.values.sumOf { it.pressed.size },nextDeadline())
    private fun prune() {
        val iterator=lanes.values.iterator()
        while(iterator.hasNext()) {
            val lane=iterator.next()
            if(lane.pressed.isEmpty() && lane.trials.isEmpty()) {iterator.remove();releaseLane(lane)}
        }
        if (winners.isNotEmpty()) {
            retainedStrokes.clear()
            lanes.values.forEach { lane -> lane.pressed.values.forEach { retainedStrokes.add(it.stroke) }; lane.trials.forEach { t->
                retainedStrokes.addAll(t.history.keys);t.keys.values.forEach{retainedStrokes.add(it.stroke)}
            } }
            pending.forEach { retainedStrokes.addAll(it.match.strokes) }; winners.keys.retainAll(retainedStrokes)
        }
    }
    private fun releaseTrial(trial:Trial) {
        expires(trial,null)
        trial.keys.clear();trial.history.clear();trial.step=0;trial.second=false;trial.completedAt=null;trial.drain=false
        if(trialPool.size<256)trialPool.addLast(trial)
    }
    private fun releaseLane(lane:Lane) {
        if(recentLanes[lane.key.row]===lane)recentLanes[lane.key.row]=null
        lane.trials.forEach(::releaseTrial);lane.trials.clear();lane.pressed.clear();lane.keyboardDevice=null;lane.mouseDevice=null
        if(lanePool.size<256)lanePool.addLast(lane)
    }
    companion object { const val MAX_LANES = 4096; const val MAX_PENDING = 4096 }
}
