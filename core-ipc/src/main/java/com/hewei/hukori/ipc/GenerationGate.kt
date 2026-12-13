package com.hewei.hukori.ipc

import java.util.concurrent.atomic.AtomicLong

/** A closed admission bit and active work count in one CAS; pausing cannot race an admission. */
class GenerationGate {
    private val state = AtomicLong()
    val accepting: Boolean get() = state.get() >= 0
    val active: Long get() = state.get() and Long.MAX_VALUE
    fun enter(): Boolean {
        while (true) {
            val before = state.get()
            if (before < 0) return false
            if (state.compareAndSet(before, before + 1)) return true
        }
    }
    fun leave() { state.decrementAndGet() }
    fun pause(): Boolean {
        while (true) {
            val before = state.get()
            if (before < 0) return false
            if (state.compareAndSet(before, before or Long.MIN_VALUE)) return true
        }
    }
    fun resume() {
        while (true) { val before = state.get(); if (before >= 0 || state.compareAndSet(before, before and Long.MAX_VALUE)) return }
    }
    inline fun <T> withLease(block: () -> T): T {
        check(enter()) { "runtime_reloading" }
        try { return block() } finally { leave() }
    }
}
