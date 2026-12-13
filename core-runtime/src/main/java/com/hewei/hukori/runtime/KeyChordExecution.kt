package com.hewei.hukori.runtime

import com.hewei.hukori.model.KeyChordAction
import com.hewei.hukori.model.KeyChordActionSpec
import kotlinx.coroutines.delay

/** The input service is borrowed; a chord owns only the events it submitted. */
interface KeyChordSession : AutoCloseable {
    fun uptimeMillis(): Long
    /** False is a proven rejection before delivery; ambiguous acknowledgements must throw. */
    fun send(event: ChordKeyEvent): Boolean
    suspend fun awaitRetired() {}
    override fun close() {}
}
data class ChordKeyEvent(val down: Boolean, val keyCode: Int, val metaState: Int, val downTime: Long, val eventTime: Long)

/** AOSP KeyEvent modifier bits. Recompute from held keys so releasing one side preserves the other. */
object KeyChordModifiers {
    fun state(keys: Collection<Int>): Int = keys.fold(0) { state, key -> state or when(key) {
        59 -> 0x41; 60 -> 0x81 // Shift
        57 -> 0x12; 58 -> 0x22 // Alt
        113 -> 0x3000; 114 -> 0x5000 // Ctrl
        117 -> 0x30000; 118 -> 0x50000 // Meta
        63 -> 0x4; 119 -> 0x8 // Sym / Function
        else -> 0
    } }
}

internal object KeyChordExecution {
    suspend fun perform(spec: KeyChordActionSpec, session: KeyChordSession, check: () -> Unit): Map<String, Any> {
        KeyChordAction.validate(spec)
        val downTime = session.uptimeMillis()
        val held = ArrayList<Int>(spec.members.size)
        var completed = 0
        var failure: Throwable? = null
        try {
            for(member in spec.members) {
                check()
                val code = member.button.code
                val meta = KeyChordModifiers.state(held)
                // Record before crossing the platform boundary: an exception can mean unknown submission.
                held += code
                val accepted = try { session.send(ChordKeyEvent(true, code, meta, downTime, session.uptimeMillis())) }
                catch(t: Throwable) { throw InputActionFailure("UNKNOWN", completed, "组合键提交结果未知，不重放", t) }
                if(!accepted) {
                    held.removeAt(held.lastIndex) // An explicit rejection did not press this key.
                    throw InputActionFailure(if(completed == 0) "REJECTED" else "PARTIAL", completed, "组合键被输入服务拒绝")
                }
                completed++
            }
            check()
            val hold = spec.holdMs.toLong()
            if(hold > 0) delay(hold) // One business hold, never a state-query loop.
            check()
        } catch(t: Throwable) { failure = t }
        finally {
            // No cancellation/scope check on cleanup. Continue releasing independent keys after a failure.
            while(held.isNotEmpty()) {
                val code = held.last()
                val meta = KeyChordModifiers.state(held)
                held.removeAt(held.lastIndex)
                try {
                    if(!session.send(ChordKeyEvent(false, code, meta, downTime, session.uptimeMillis())))
                        throw InputActionFailure("RELEASE_REJECTED", completed, "按键 $code 释放被拒绝")
                } catch(t: Throwable) {
                    if(failure == null) failure = t else if(failure !== t) failure.addSuppressed(t)
                }
            }
        }
        failure?.let { throw it }
        return mapOf("status" to "DISPATCHED", "method" to "KEYBOARD", "displayId" to spec.displayId.toInt(),
            "keyCodes" to spec.members.map { it.button.code }, "completed" to completed,
            "released" to completed, "holdMs" to spec.holdMs.toLong(), "stopReason" to "COMPLETED")
    }
}
