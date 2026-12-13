package com.hewei.hukori.hook

import com.hewei.hukori.model.ScriptNode
import com.hewei.hukori.model.SystemControlPlan
import com.hewei.hukori.model.SystemControls
import com.hewei.hukori.runtime.AwakeSnapshot
import com.hewei.hukori.runtime.RunToken
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class HukoriKeepAwakeOwnerTest {
    private fun plan(operation: String) = SystemControls.parse(ScriptNode(provider = SystemControls.AWAKE,
        configuration = mapOf("operation" to JsonPrimitive(operation))))
    private class Session : HukoriKeepAwakeSession {
        var enabled = false
        var closed = 0
        var failClose = false
        var duringRead: (() -> Unit)? = null
        val operations = ArrayList<String>()
        override val idle get() = !enabled
        override fun snapshot(): AwakeSnapshot {
            val current = enabled
            duringRead?.also { duringRead = null }?.invoke()
            return AwakeSnapshot(current, current)
        }
        override fun configure(plan: SystemControlPlan, token: RunToken) {
            operations += plan.text("operation")
            enabled = plan.target { enabled }
        }
        override fun close() { if (failClose) error("source still in flight"); closed++; enabled = false }
    }
    @Test fun coldReadAndDisableDoNotCreateAPlatformAndToggleIsChosenOnce() {
        val created = ArrayList<Session>()
        val owner = HukoriKeepAwakeOwner { Session().also(created::add) }
        assertEquals(AwakeSnapshot(false, false), owner.snapshot(0))
        owner.configure(0, owner.generation, plan("DISABLE"), RunToken()); assertTrue(created.isEmpty())
        owner.configure(0, owner.generation, plan("TOGGLE"), RunToken())
        val active = created.single()
        assertEquals(listOf("ENABLE"), active.operations)
        // A committed sleep changes the live state after the toggle's read.
        active.duringRead = { active.enabled = false }
        owner.configure(0, owner.generation, plan("TOGGLE"), RunToken())
        assertEquals(listOf("ENABLE", "DISABLE"), active.operations); assertFalse(active.enabled)
        owner.close(); assertEquals(1, active.closed)
    }
    @Test fun oldResetCannotClearANewerOwnerAndOldBindingCannotReenter() {
        val created = ArrayList<Session>()
        val owner = HukoriKeepAwakeOwner { Session().also(created::add) }
        val old = owner.generation
        owner.configure(0, old, plan("ENABLE"), RunToken())
        val next = owner.invalidate()
        assertFalse(owner.snapshot(0).enabled)
        assertThrows(IllegalStateException::class.java) { owner.configure(0, old, plan("ENABLE"), RunToken()) }
        owner.configure(10, next, plan("ENABLE"), RunToken())
        assertEquals(1, created.first().closed)
        owner.clearBefore(next)
        assertTrue(owner.snapshot(10).enabled); assertFalse(owner.snapshot(0).enabled)
        assertEquals(0, created.last().closed)
        owner.close()
    }
    @Test fun invalidationDuringCreationAndReadCannotPublishUnderTheNewUser() {
        val session = Session()
        lateinit var owner: HukoriKeepAwakeOwner
        owner = HukoriKeepAwakeOwner { owner.invalidate(); session }
        assertThrows(IllegalStateException::class.java) { owner.configure(0, owner.generation, plan("ENABLE"), RunToken()) }
        assertTrue(session.operations.isEmpty()); assertFalse(owner.empty)
        owner.clearBefore(owner.generation); assertEquals(1, session.closed)
        val next = Session()
        owner = HukoriKeepAwakeOwner { next }
        owner.configure(0, owner.generation, plan("ENABLE"), RunToken())
        next.duringRead = { owner.invalidate() }
        assertFalse(owner.snapshot(0).enabled)
        owner.close()
    }
    @Test fun failedRetirementRetainsOldOwnerAndPreventsOverlappingRegistration() {
        val created = ArrayList<Session>()
        val owner = HukoriKeepAwakeOwner { Session().also(created::add) }
        owner.configure(0, owner.generation, plan("ENABLE"), RunToken())
        val old = created.single().apply { failClose = true }
        val next = owner.invalidate()
        assertThrows(IllegalStateException::class.java) { owner.configure(10, next, plan("ENABLE"), RunToken()) }
        assertEquals(1, created.size); assertFalse(owner.empty)
        old.failClose = false
        owner.configure(10, next, plan("ENABLE"), RunToken())
        assertEquals(1, old.closed); assertEquals(2, created.size)
        owner.close(); owner.close(); assertEquals(1, created.last().closed)
    }
}
