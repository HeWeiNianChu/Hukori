package com.hewei.hukori.hook

/** Caller owns serialization. Failed restores remain owned and can be retried at lifecycle exit. */
internal class SystemBarRestorations {
    private val pending = ArrayList<() -> Unit>()
    val empty get() = pending.isEmpty()
    fun remember(restore: () -> Unit) {
        check(pending.size < 128) { "系统栏待恢复项达到上限" }
        pending += restore
    }
    fun restore(): Throwable? {
        var failure: Throwable? = null
        for (index in pending.lastIndex downTo 0) {
            try { pending[index](); pending.removeAt(index) }
            catch (t: Throwable) { if (failure == null) failure = t else if (failure !== t) failure.addSuppressed(t) }
        }
        return failure
    }
}
