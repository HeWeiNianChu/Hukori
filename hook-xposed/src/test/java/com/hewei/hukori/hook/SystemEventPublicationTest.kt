package com.hewei.hukori.hook

import com.hewei.hukori.model.Providers
import com.hewei.hukori.model.TriggerEvent
import com.hewei.hukori.runtime.TriggerRouter
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** Uses the production publisher with an in-flight observer; no Android hook is installed. */
class SystemEventPublicationTest {
    @Test fun authenticationAndCredentialPublicationKeepTheEntrancePlan() {
        for (id in setOf(Providers.AUTHENTICATION, Providers.CREDENTIAL)) {
            var revision = 1L
            val events = ArrayList<Pair<TriggerEvent, Long>>()
            val sources = SystemEventSources("system_server", javaClass.classLoader!!, null, { 0 },
                { TriggerRouter.Plan(revision, emptyMap(), setOf(id), emptyMap(), emptySet()) },
                { _, _, _ -> error("no device hook may be installed by this host test") }, null,
                { event, rev -> events += event to rev }, { _, _ -> })
            try {
                val scope = sources.javaClass.getDeclaredField("directScope").apply { isAccessible = true }.get(sources) as SourceEventScope
                val publish = sources.javaClass.getDeclaredMethod("publishDirect", String::class.java, Int::class.javaPrimitiveType, Map::class.java).apply { isAccessible = true }
                var capturedNanos = 0L
                val observer = scope.observer(object : SystemEventSources.Observer {
                    override fun before(receiver: Any?, args: Array<Any?>): Any {
                        capturedNanos = scope.activeOrCapture().nanos
                        return "credential-result"
                    }
                    override fun after(receiver: Any?, args: Array<Any?>, state: Any?, result: Any?, error: Throwable?) {
                        assertEquals("credential-result", state)
                        publish.invoke(sources, id, 0, mapOf<String, JsonElement>("result" to JsonPrimitive("SUCCESS")))
                    }
                })
                val old = observer.before(null, emptyArray())
                val entranceNanos = capturedNanos
                revision = 2
                observer.after(null, emptyArray(), old, null, null)
                // Stable sources retain old occurrences for waiters, with their original plan
                // identity; downstream admission must not reinterpret them as new-plan events.
                assertEquals(1, events.size)
                assertEquals(1L, events.single().second)
                assertEquals(entranceNanos, events.single().first.capturedNanos)
                val current = observer.before(null, emptyArray())
                observer.after(null, emptyArray(), current, null, null)
                assertEquals(2, events.size)
                assertEquals(listOf(1L, 2L), events.map { it.second })
                assertEquals(capturedNanos, events.last().first.capturedNanos)
                val retired = observer.before(null, emptyArray())
                sources.close()
                observer.after(null, emptyArray(), retired, null, null)
                assertEquals(2, events.size)
            } finally { sources.close() }
        }
    }
}
