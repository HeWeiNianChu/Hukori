package com.hewei.hukori.hook

/** A temporary override retains the latest framework-authored value until restoration succeeds. */
internal class SystemBarOwnedValue<T>(var original: T) {
    var active = false; private set
    private var forced: T? = null
    fun authored(value: T, replacement: Boolean = false) {
        if (!active || replacement || value != forced) original = value
    }
    fun force(value: T, write: (T) -> Unit) {
        active = true
        forced = value // Retain ownership even when a setter changes state and then throws.
        write(value)
    }
    fun restore(write: (T) -> Unit) {
        if (!active) return
        write(original)
        active = false
        forced = null
    }
}
