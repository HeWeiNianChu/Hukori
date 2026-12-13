package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class MediaTransportContractTest {
    interface Callback
    class Old { var calls = 0; fun play() { calls++ } }
    class WithCaller { var got: Pair<String, Callback>? = null; fun play(pkg: String, cb: Callback) { got = pkg to cb } }
    class Modern { var pkg = ""; var calls = 0; fun play(value: String) { pkg = value; calls++; error("reply lost") } }
    private fun prepare(value: Any, cb: () -> Any = { error("callback must not be read for this layout") }) =
        MediaTransportContract.prepare(HukoriCallTarget(value, value.javaClass), "play", "android", Callback::class.java, cb)
    @Test fun preservesEachExactLayoutAndDoesNotProbeWithPlayback() {
        val old = Old(); val command = prepare(old); assertEquals(0, old.calls); command.invokeWithArguments(); assertEquals(1, old.calls)
        val value = WithCaller(); val cb = object : Callback { }; val attributed = prepare(value) { cb }
        assertNull(value.got); attributed.invokeWithArguments(); assertEquals("android" to cb, value.got)
    }
    @Test fun transportFailuresAreNotSwallowedOrRetried() {
        val value = Modern(); val command = prepare(value); assertEquals(0, value.calls)
        assertThrows(IllegalStateException::class.java) { command.invokeWithArguments() }
        assertEquals(1, value.calls); assertEquals("android", value.pkg)
        assertThrows(RuntimeException::class.java) { prepare(Any()) }
    }
    class Component
    class OldSessions {
        var user = -1
        fun getSessions(component: Component?, selected: Int): List<String> { user = selected; return listOf("old") }
    }
    class FilteredSessions {
        var user = -1; var filter: String? = "unset"; var calls = 0
        fun getSessions(component: Component?, selected: Int, packageFilter: String?): List<String> {
            user = selected; filter = packageFilter; calls++; return listOf("filtered")
        }
    }
    @Test fun sessionLookupAdaptsTheOptionalPackageFilterBeforeExecution() {
        val old = OldSessions()
        val oldCall = MediaTransportContract.sessions(HukoriCallTarget(old, old.javaClass), Component::class.java)
        assertEquals(-1, old.user)
        assertEquals(listOf("old"), oldCall.invokeWithArguments(null, 10)); assertEquals(10, old.user)
        val modern = FilteredSessions()
        val call = MediaTransportContract.sessions(HukoriCallTarget(modern, modern.javaClass), Component::class.java)
        assertEquals(0, modern.calls)
        assertEquals(listOf("filtered"), call.invokeWithArguments(null, 12))
        assertEquals(12, modern.user); assertNull(modern.filter); assertEquals(1, modern.calls)
    }
}
