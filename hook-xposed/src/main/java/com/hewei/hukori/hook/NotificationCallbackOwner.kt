package com.hewei.hukori.hook

/** A preparation generation cannot retire while a callback still borrows its binding.
 * Idle notification is completion-driven; no worker, timer or repeated state query is created.
 */
internal class NotificationCallbackOwner(private val onIdle: () -> Unit) {
    private val lock = Any()
    private var accepting = true
    private var active = 0
    fun enter(): Boolean = synchronized(lock) {
        if (!accepting) false else { active++; true }
    }
    fun leave() {
        val idle = synchronized(lock) { check(active > 0); --active == 0 }
        if (idle) onIdle()
    }
    fun stopIfIdle(): Boolean = synchronized(lock) {
        if (active != 0) false else { accepting = false; true }
    }
    val idle: Boolean get() = synchronized(lock) { active == 0 }
}
