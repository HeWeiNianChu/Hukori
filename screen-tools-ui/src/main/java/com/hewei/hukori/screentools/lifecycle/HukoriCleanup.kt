package com.hewei.hukori.screentools.lifecycle

/** A failed release must not prevent independent owners from releasing their resources. */
internal class HukoriCleanup {
    private var failure: Throwable? = null
    fun attempt(release: () -> Unit) {
        try { release() } catch (error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
        }
    }
    fun finish() { failure?.let { throw it } }
}
