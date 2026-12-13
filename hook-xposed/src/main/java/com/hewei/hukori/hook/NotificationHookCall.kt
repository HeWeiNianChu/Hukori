package com.hewei.hukori.hook

/** Isolates module failures without calling the intercepted method twice or swallowing its error. */
internal class NotificationHookCall(private val original: () -> Any?) {
    private var outcome: Result<Any?>? = null
    private var dropOnFailure = false
    private var syntheticPreparation = false
    fun proceed(): Any? {
        val result = outcome ?: runCatching(original).also { outcome = it }
        return result.getOrThrow()
    }
    /** Only for our synthetic delivery, never an application's native post. */
    fun failSyntheticPreparation() { syntheticPreparation = true }
    fun suppressSyntheticOnFailure() { dropOnFailure = true }
    fun run(report: (Throwable) -> Unit, body: (NotificationHookCall) -> Any?): Any? = try { body(this) }
    catch (failure: Throwable) {
        if (outcome?.exceptionOrNull() === failure) throw failure
        runCatching { report(failure) }
        if (syntheticPreparation) throw IllegalStateException("通知恢复副本未完成", failure)
        val finished = outcome
        if (finished != null) finished.getOrThrow() else if (dropOnFailure) null else proceed()
    }
}
