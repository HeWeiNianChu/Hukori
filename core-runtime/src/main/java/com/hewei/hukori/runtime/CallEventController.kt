package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*

/** Pure carrier-call lifecycle. Time enters from elapsedRealtime; no state reads or polling. */
class CallEventController(private val maxCalls: Int = 256) {
    data class Owner(val key: String, val provider: String, val threshold: Long? = null)
    data class Fence(val epoch: Long, val user: Int, val owners: List<Owner>)
    data class Snapshot(val id: String, val state: Int, val direction: String?, val number: String?,
        val startedAt: Long?, val connectedAt: Long?, val connectedElapsed: Long?,
        val elapsed: Long, val wall: Long, val disconnectCause: Int? = null)
    data class Emission(val event: TriggerEvent, val revision: Long, val epoch: Long)
    data class Effects(val events: List<Emission> = emptyList(), val deadline: Long? = null)
    private data class Session(val fence: Fence, var snapshot: Snapshot, var admitted: Boolean = false,
        var ringing: Boolean = false, var dialing: Boolean = false, var connected: Boolean = false,
        var connectElapsed: Long? = null, var connectWall: Long? = null,
        var disconnectElapsed: Long? = null, var disconnectWall: Long? = null,
        var ended: Boolean = false, var missed: Boolean = false, var logType: Int? = null,
        val reached: MutableSet<String> = HashSet())
    private val lock = Any()
    private var epoch = 0L
    private var user = -1
    private var revision = 0L
    private var owners = emptyMap<String, Owner>()
    private val sessions = LinkedHashMap<String, Session>()
    var overflow: Long = 0; private set

    fun update(userId: Int, plan: TriggerRouter.Plan): Effects = synchronized(lock) {
        if (user != userId) { epoch++; sessions.clear(); user = userId }
        revision = plan.revision
        owners = plan.byKey.values.flatten().filter { it.trigger.spec.provider in TelephonyTriggers.calls }.associate { row ->
            row.telephonyKey to Owner(row.telephonyKey, row.trigger.spec.provider,
                if (row.trigger.spec.provider == TelephonyTriggers.DURATION) TelephonyTriggers.durationMillis(row.trigger.spec) else null)
        }
        sessions.entries.removeAll { (_, session) -> session.fence.owners.none { it.key in owners } }
        Effects(deadline = deadlineLocked())
    }
    fun fence(): Fence = synchronized(lock) { Fence(epoch, user, owners.values.toList()) }
    fun epoch(): Long = synchronized(lock) { epoch }
    fun contains(id: String): Boolean = synchronized(lock) { id in sessions }
    fun callIds(): Set<String> = synchronized(lock) { sessions.keys.toSet() }
    fun created(fence: Fence, snapshot: Snapshot, restored: Boolean = false): Effects = synchronized(lock) {
        if (restored || fence.epoch != epoch || fence.user != user || fence.owners.isEmpty() || snapshot.id in sessions)
            return@synchronized Effects(deadline = deadlineLocked())
        if (sessions.size >= maxCalls) { overflow++; return@synchronized Effects(deadline = deadlineLocked()) }
        sessions[snapshot.id] = Session(fence, snapshot)
        Effects(deadline = deadlineLocked())
    }
    fun changed(snapshot: Snapshot, admitted: Boolean = false, committed: Boolean = true): Effects = synchronized(lock) {
        val session = sessions[snapshot.id] ?: return@synchronized Effects(deadline = deadlineLocked())
        if (!committed) return@synchronized Effects(deadline = deadlineLocked())
        session.snapshot = snapshot
        session.admitted = session.admitted || admitted
        val events = ArrayList<Emission>()
        if (!session.ended) {
            // Telecom may cancel a disconnect while retrying another ConnectionService.
            // Only a later committed live state can restore its future duration deadline.
            if (snapshot.state in setOf(ACTIVE, HOLD) && session.disconnectElapsed != null) {
                session.disconnectElapsed = null; session.disconnectWall = null
            }
            if (session.admitted && snapshot.direction == "INCOMING" && snapshot.state in setOf(RINGING, SIMULATED_RINGING) && !session.ringing) {
                session.ringing = true; emit(session, TelephonyTriggers.RINGING, events)
            }
            if (snapshot.state == DIALING && snapshot.direction == "OUTGOING" && !session.dialing) {
                session.dialing = true; emit(session, TelephonyTriggers.DIALING, events)
            }
            if (!session.connected && snapshot.direction in setOf("INCOMING", "OUTGOING") &&
                snapshot.state in setOf(ACTIVE, HOLD) && snapshot.connectedElapsed != null && snapshot.connectedAt != null &&
                snapshot.connectedElapsed in 0..snapshot.elapsed && snapshot.connectedAt > 0) {
                session.connected = true; session.connectElapsed = snapshot.connectedElapsed; session.connectWall = snapshot.connectedAt
                emit(session, TelephonyTriggers.CONNECTED, events)
            }
            if (snapshot.state in setOf(DISCONNECTED, ABORTED)) {
                stop(session, snapshot.elapsed, snapshot.wall)
                session.ended = true
                emit(session, TelephonyTriggers.ENDED, events)
            }
        }
        Effects(events, deadlineLocked())
    }
    /** Actual ConnectionService disconnect notification, possibly before delayed diagnostic commit. */
    fun disconnected(id: String, elapsed: Long, wall: Long): Effects = synchronized(lock) {
        sessions[id]?.let { stop(it, elapsed, wall) }
        Effects(deadline = deadlineLocked())
    }
    fun classified(snapshot: Snapshot, type: Int): Effects = synchronized(lock) {
        val events = ArrayList<Emission>()
        sessions[snapshot.id]?.let { session ->
            session.snapshot = snapshot
            if (session.logType !in setOf(REJECTED_TYPE, BLOCKED_TYPE)) session.logType = type
            if (type == MISSED_TYPE) missed(session, events)
        }
        Effects(events, deadlineLocked())
    }
    fun remove(id: String, completed: Boolean = false): Effects = synchronized(lock) {
        val events = ArrayList<Emission>()
        sessions.remove(id)?.let { session ->
            // Wait for canonical classification before using the terminal cause on no-log paths.
            if (completed && session.ended && session.logType == null && session.snapshot.disconnectCause == MISSED_CAUSE)
                missed(session, events)
        }
        Effects(events, deadlineLocked())
    }
    fun deadline(): Long? = synchronized(lock) { deadlineLocked() }
    fun size(): Int = synchronized(lock) { sessions.size }
    fun invalidate(): Effects = synchronized(lock) { epoch++; sessions.clear(); owners = emptyMap(); Effects() }
    fun reached(now: Long, wall: Long): Effects = synchronized(lock) {
        val events = ArrayList<Emission>()
        sessions.values.forEach { session ->
            val connected = session.connectElapsed
            if (connected != null && session.disconnectElapsed == null && !session.ended) {
                session.fence.owners.filter { it.key in owners && it.provider == TelephonyTriggers.DURATION && it.key !in session.reached }
                    .groupBy { it.threshold }.forEach { (threshold, group) ->
                        if (threshold != null && now >= connected && now - connected >= threshold) {
                            group.forEach { session.reached += it.key }
                            emit(session, TelephonyTriggers.DURATION, events, group.map { it.key }, threshold, now, wall)
                        }
                    }
            }
        }
        Effects(events, deadlineLocked())
    }
    private fun stop(session: Session, elapsed: Long, wall: Long) {
        if (session.disconnectElapsed == null) { session.disconnectElapsed = elapsed; session.disconnectWall = wall }
    }
    private fun missed(session: Session, events: MutableList<Emission>) {
        if (!session.missed && !session.connected && session.snapshot.direction == "INCOMING" &&
            session.snapshot.disconnectCause != REJECTED_CAUSE && session.logType !in setOf(REJECTED_TYPE, BLOCKED_TYPE)) {
            session.missed = true; emit(session, TelephonyTriggers.MISSED, events)
        }
    }
    private fun deadlineLocked(): Long? = sessions.values.asSequence().filter { it.connected && !it.ended && it.disconnectElapsed == null }
        .flatMap { session -> session.fence.owners.asSequence().filter {
            it.key in owners && it.provider == TelephonyTriggers.DURATION && it.key !in session.reached && it.threshold != null
        }.map { Math.addExact(requireNotNull(session.connectElapsed), requireNotNull(it.threshold)) } }.minOrNull()

    private fun emit(session: Session, provider: String, out: MutableList<Emission>,
        eligible: List<String> = session.fence.owners.filter { it.provider == provider && it.key in owners }.map { it.key },
        threshold: Long? = null, elapsed: Long = session.snapshot.elapsed, wall: Long = session.snapshot.wall) {
        if (eligible.isEmpty() || session.snapshot.direction !in setOf("INCOMING", "OUTGOING")) return
        val value = session.snapshot
        out += Emission(TriggerEvent(provider = provider, userId = user, timestamp = wall, values = buildMap {
            put("callId", JsonPrimitive(value.id)); put("number", value.number?.let(::JsonPrimitive) ?: JsonNull)
            put("direction", value.direction?.let(::JsonPrimitive) ?: JsonNull); put("connected", JsonPrimitive(session.connected))
            put("startedAt", value.startedAt?.let(::JsonPrimitive) ?: JsonNull)
            put("connectedAt", session.connectWall?.let(::JsonPrimitive) ?: JsonNull)
            put("endedAt", session.disconnectWall?.let(::JsonPrimitive) ?: JsonNull)
            put("durationMillis", session.connectElapsed?.let { JsonPrimitive(((session.disconnectElapsed ?: elapsed) - it).coerceAtLeast(0)) } ?: JsonNull)
            put("disconnectCause", value.disconnectCause?.let(::JsonPrimitive) ?: JsonNull)
            put("eligibleSubscriptions", JsonArray(eligible.map(::JsonPrimitive)))
            threshold?.let { put("thresholdMillis", JsonPrimitive(it)) }
        }), revision, session.fence.epoch)
    }
    companion object {
        const val DIALING = 3; const val RINGING = 4; const val ACTIVE = 5; const val HOLD = 6
        const val DISCONNECTED = 7; const val ABORTED = 8; const val ANSWERED = 11; const val SIMULATED_RINGING = 13
        const val MISSED_CAUSE = 5; const val REJECTED_CAUSE = 6
        const val MISSED_TYPE = 3; const val REJECTED_TYPE = 5; const val BLOCKED_TYPE = 6
    }
}
