package com.hewei.hukori.runtime

/** Engine rejection/completion can close synchronously during final user/plan admission.
 * Defer the platform release until that admission lock has been left, then close exactly once.
 */
class TimeExecutionLease(private val release: () -> Unit) : AutoCloseable {
    private val lock = Any()
    private var requested = false
    private var transferred = false
    private var released = false
    private fun transition(request: Boolean, transfer: Boolean) {
        val close = synchronized(lock) {
            requested = requested || request
            transferred = transferred || transfer
            if (requested && transferred && !released) { released = true; true } else false
        }
        if (close) release()
    }
    override fun close() = transition(request = true, transfer = false)
    fun admissionFinished() = transition(request = false, transfer = true)
}
