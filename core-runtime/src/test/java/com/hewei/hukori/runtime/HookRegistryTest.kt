package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test

class HookRegistryTest {
    private class Backend : HookBackend<String, Int, String> {
        var serial = 0
        var fail = false
        val handles = mutableMapOf<Int, List<String>>()
        val removed = mutableListOf<Int>()
        override fun install(key: String, owners: List<String>, generation: Long): Int {
            check(!fail) { "simulated framework installation failure" }
            return (++serial).also { handles[it] = owners }
        }
        override fun replace(handle: Int, owners: List<String>, generation: Long): Int {
            check(!fail) { "simulated atomic replacement failure" }
            handles.remove(handle)
            return (++serial).also { handles[it] = owners }
        }
        override fun remove(handle: Int) { handles.remove(handle); removed.add(handle) }
    }
    @Test fun sharedOwnersAndLastOwnerRemoval() {
        val backend = Backend(); val registry = HookRegistry(backend)
        assertTrue(registry.update(mapOf("method" to listOf("rule-a", "rule-b")), 1).isEmpty())
        assertEquals(1, registry.size); assertEquals(1, backend.handles.size)
        registry.update(mapOf("method" to listOf("rule-b")), 2)
        assertEquals(listOf("rule-b"), backend.handles.values.single())
        assertTrue(backend.removed.isEmpty())
        registry.update(emptyMap(), 3)
        assertEquals(0, registry.size); assertEquals(1, backend.removed.size)
    }
    @Test fun failedInstallRemainsRetryable() {
        val backend = Backend(); val registry = HookRegistry(backend)
        backend.fail = true
        assertTrue("method" in registry.update(mapOf("method" to listOf("rule")), 1))
        assertEquals(0, registry.size)
        backend.fail = false
        assertTrue(registry.update(mapOf("method" to listOf("rule")), 2).isEmpty())
        assertEquals(1, registry.size)
    }
    @Test fun failedAtomicReplacementRetainsUnhookOwnership() {
        val backend = Backend(); val registry = HookRegistry(backend)
        registry.update(mapOf("method" to listOf("old")), 1)
        backend.fail = true
        assertTrue("method" in registry.update(mapOf("method" to listOf("new")), 2))
        assertEquals(listOf("old"), backend.handles.values.single())
        registry.update(emptyMap(), 3)
        assertTrue(backend.handles.isEmpty())
        assertEquals(0, registry.size)
    }
}
