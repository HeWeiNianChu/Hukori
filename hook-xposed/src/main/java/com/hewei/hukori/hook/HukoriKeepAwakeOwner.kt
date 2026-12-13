package com.hewei.hukori.hook

import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.runtime.AwakeSnapshot
import com.hewei.hukori.runtime.RunToken
import java.util.concurrent.atomic.AtomicLong

internal interface HukoriKeepAwakeSession : AutoCloseable {
    fun snapshot(): AwakeSnapshot
    val idle: Boolean
    fun configure(plan: SystemControlPlan, token: RunToken)
}

/** Mutations run on AWAKE. Snapshot readers and reset admission never call a platform service. */
internal class HukoriKeepAwakeOwner(private val create: (Int) -> HukoriKeepAwakeSession) : AutoCloseable {
    private data class Owner(val user: Int, val epoch: Long, val session: HukoriKeepAwakeSession)
    private val epoch = AtomicLong()
    @Volatile private var owner: Owner? = null
    val generation get() = epoch.get()
    val idle get() = owner?.session?.idle != false
    val empty get() = owner == null
    fun snapshot(user: Int): AwakeSnapshot {
        val selected = owner
        val stamp = epoch.get()
        if (selected == null || selected.user != user || selected.epoch != stamp) return AwakeSnapshot(false, false)
        val value = selected.session.snapshot()
        return if (owner === selected && epoch.get() == stamp) value else AwakeSnapshot(false, false)
    }
    fun configure(user: Int, expected: Long, plan: SystemControlPlan, token: RunToken) {
        token.check(); check(expected == epoch.get()) { "常亮用户已切换" }
        val enable = plan.target { snapshot(user).enabled }
        // A source event can change ENABLED during preparation. TOGGLE is evaluated only once.
        val selectedPlan = plan.copy(values = plan.values + ("operation" to if (enable) "ENABLE" else "DISABLE"))
        if (owner?.let { it.user != user || it.epoch != expected } == true) close()
        token.check(); check(expected == epoch.get()) { "常亮用户已切换" }
        if (!enable) { owner?.session?.configure(selectedPlan, token); return }
        val selected = owner ?: Owner(user, expected, create(user)).also { owner = it }
        // Retain this owner if cancellation/reset raced creation; the queued retirement owns it.
        token.check(); check(expected == epoch.get()) { "常亮用户已切换" }
        selected.session.configure(selectedPlan, token)
    }
    fun invalidate(): Long = epoch.incrementAndGet()
    fun clearBefore(generation: Long) { if (owner?.epoch?.let { it < generation } == true) close() }
    override fun close() { owner?.session?.close(); owner = null }
}
