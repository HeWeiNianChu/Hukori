package com.hewei.hukori.runtime

import com.hewei.hukori.model.KeyWindowChange
import java.util.ArrayDeque

/** Owns only buffered input copies. All calls are serialized by the input source owner. */
class KeyInputCapture<E>(private val copy: (E) -> E, private val release: (E) -> Unit,
    private val replay: (List<Frame<E>>) -> Boolean, private val capacity: Int = 256) {
    data class Frame<E>(val event: E, val strokes: Set<Long>, val time: Long, val policyFlags: Int, val deferredPolicy: Boolean, val buttonStrokes: Map<Int,Long> = emptyMap(), val initialButtons: Int = 0, val suppressedButtons: Int = 0)
    private enum class Outcome { WAIT, CONSUME, RESTORE, CANCEL }
    private data class Stroke(var outcome: Outcome, var deadline: Long, var window: KeyWindowChange, var ended: Boolean = false, val limit: Long = deadline, var pins: Int = 0)
    private val strokes = LinkedHashMap<Long, Stroke>()
    private val frames = ArrayDeque<Frame<E>>()
    var overflow = 0L; private set
    var replayRejected = 0L; private set
    var retainedPeak = 0; private set
    val retained get() = frames.size
    val trackedCount get() = strokes.size
    val remaining get() = capacity-frames.size
    /** Called before prequeue returns: once held, the matching filter callback must consume it. */
    fun reserve(stroke: Long, deadline: Long, window: KeyWindowChange): Boolean {
        val old = strokes[stroke]
        if (old != null) {
            if (old.outcome == Outcome.WAIT) { old.deadline = minOf(old.deadline,deadline); if(window==KeyWindowChange.CANCEL) old.window=window }
            return old.outcome == Outcome.WAIT || old.outcome == Outcome.CONSUME || old.outcome == Outcome.CANCEL
        }
        if (strokes.size >= capacity) { overflow++; return false }
        strokes[stroke] = Stroke(Outcome.WAIT,deadline,window)
        return true
    }
    fun held(stroke: Long) = strokes[stroke]?.outcome.let { it == Outcome.WAIT || it == Outcome.CONSUME || it == Outcome.CANCEL }
    fun tracked(stroke: Long) = stroke in strokes
    /** A pointer's BUTTON_RELEASE precedes its final UP/MOVE snapshot. Keep the disposition
     * until the pointer adapter has processed that snapshot, even when copies already flushed. */
    fun pin(stroke: Long) { strokes[stroke]?.let { it.pins++ } }
    fun unpin(stroke: Long) { strokes[stroke]?.let { check(it.pins>0);it.pins-- };trim() }
    fun hasWaiting() = strokes.values.any { it.outcome==Outcome.WAIT }
    fun passthrough(stroke: Long) { if(stroke !in strokes && strokes.size<capacity)strokes[stroke]=Stroke(Outcome.RESTORE,0,KeyWindowChange.REPLAY) }
    fun restored(stroke: Long) = strokes[stroke]?.outcome == Outcome.RESTORE
    fun waiting(stroke: Long) = strokes[stroke]?.outcome == Outcome.WAIT
    fun canConsume(ids: Set<Long>) = ids.isNotEmpty() && ids.all { strokes[it]?.outcome.let { outcome -> outcome==Outcome.WAIT || outcome==Outcome.CONSUME } }
    fun consume(ids: Set<Long>): Boolean {
        if (!canConsume(ids)) return false
        ids.forEach { strokes[it]?.outcome = Outcome.CONSUME }; flush(); return true
    }
    /** Ownership transfers only through copy; the caller still releases its borrowed/filter input. */
    fun buffer(event: E, ids: Set<Long>, time: Long, flags: Int, deferredPolicy: Boolean, buttonStrokes: Map<Int,Long> = emptyMap(), initialButtons: Int = 0): Boolean {
        if (ids.isEmpty() || ids.none(::tracked)) return false
        // A suppressed key's repeats and release do not need another owned event or replay slot.
        if(buttonStrokes.isEmpty() && ids.all {strokes[it]?.outcome.let {o->o==Outcome.CONSUME || o==Outcome.CANCEL}})return true
        if (frames.size >= capacity) { overflow++; restoreAll(); if(frames.size>=capacity)return false }
        frames.addLast(Frame(copy(event),ids+buttonStrokes.values,time,flags,deferredPolicy,buttonStrokes.toMap(),initialButtons)); retainedPeak=maxOf(retainedPeak,frames.size)
        flush(); return true
    }
    fun end(stroke: Long) { strokes[stroke]?.ended=true; flush(); trim() }
    fun reconcile(claims: List<KeyGestureMachine.Claim>, now: Long) {
        val interests=HashMap<Long,Pair<Long,KeyWindowChange>>()
        claims.forEach { claim -> claim.strokes.forEach { id ->
            val old=interests[id];val deadline=claim.until ?: now
            interests[id]=maxOf(old?.first ?: 0,deadline) to if(old?.second==KeyWindowChange.CANCEL || claim.windowChange==KeyWindowChange.CANCEL)KeyWindowChange.CANCEL else KeyWindowChange.REPLAY
        } }
        strokes.forEach { (id,stroke) -> if(stroke.outcome==Outcome.WAIT) {
            val interest=interests[id]
            if(interest==null || interest.first<=now || stroke.limit<=now) stroke.outcome=Outcome.RESTORE
            else { stroke.deadline=minOf(stroke.limit,interest.first);stroke.window=interest.second }
        } }
        flush(); trim()
    }
    fun expire(now: Long) { strokes.values.filter { it.outcome==Outcome.WAIT && it.deadline<=now }.forEach { it.outcome=Outcome.RESTORE };flush();trim() }
    fun restore(ids: Set<Long>) { ids.forEach {id->strokes[id]?.takeIf{it.outcome==Outcome.WAIT}?.outcome=Outcome.RESTORE};flush();trim() }
    fun restoreAll() { strokes.values.filter { it.outcome==Outcome.WAIT }.forEach { it.outcome=Outcome.RESTORE };flush();trim() }
    fun focusChanged():Boolean {
        // A physical frame shared by candidates with different preferences follows cancellation.
        val cancel=strokes.values.any { it.window==KeyWindowChange.CANCEL }
        strokes.values.filter { it.outcome==Outcome.WAIT || cancel && it.outcome==Outcome.RESTORE }.forEach { it.outcome=if(cancel)Outcome.CANCEL else Outcome.RESTORE }
        flush();trim()
        return cancel
    }
    fun cancelAll() {strokes.values.forEach {it.outcome=Outcome.CANCEL};flush();trim()}
    /** Overload or user teardown: no new input effects, pending copies are owned until release. */
    fun abortAll(){strokes.values.forEach{it.outcome=Outcome.CANCEL};while(frames.isNotEmpty())release(frames.removeFirst().event);trim()}
    fun cancel(ids: Set<Long>) { ids.forEach { strokes[it]?.outcome=Outcome.CANCEL };flush();trim() }
    fun nextDeadline(): Long? = strokes.values.filter { it.outcome==Outcome.WAIT }.minOfOrNull { it.deadline }
    fun close() { while(frames.isNotEmpty())release(frames.removeFirst().event);strokes.clear() }
    /** A real replay-completion notification retries admission; no timer or polling fallback. */
    fun replayAvailable() {flush();trim()}
    private fun flush() {
        if(frames.isEmpty())return
        val ready=ArrayList<Frame<E>>()
        var count=0
        for(frame in frames) {
            val outcomes=frame.strokes.mapNotNull { strokes[it]?.outcome }
            if(outcomes.any { it==Outcome.WAIT })break
            count++
            if(frame.buttonStrokes.isNotEmpty()) {
                val suppressed=frame.buttonStrokes.entries.filter {strokes[it.value]?.outcome.let {o->o==Outcome.CONSUME || o==Outcome.CANCEL}}.fold(0) {bits,entry->bits or entry.key}
                ready.add(frame.copy(suppressedButtons=suppressed))
            } else if(outcomes.none { it==Outcome.CONSUME || it==Outcome.CANCEL })ready.add(frame)
        }
        // Rejection does not transfer ownership. Retain the original frames until capacity is
        // actually released, or the owner explicitly cancels them at a lifecycle boundary.
        if(ready.isNotEmpty() && !replay(ready)) {replayRejected++;return}
        val transferred=java.util.Collections.newSetFromMap(java.util.IdentityHashMap<E,Boolean>())
        ready.forEach {transferred.add(it.event)}
        repeat(count) {val removed=frames.removeFirst();if(removed.event !in transferred)release(removed.event)}
    }
    private fun trim() {
        val buffered=frames.flatMapTo(HashSet()) { it.strokes }
        strokes.entries.removeAll { it.value.ended && it.value.pins==0 && it.value.outcome!=Outcome.WAIT && it.key !in buffered }
    }
}
