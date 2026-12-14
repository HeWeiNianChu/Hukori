package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class ClipboardMethodContractTest {
    class Clip
    class Old {
        var calls = 0; var pkg: String? = null
        fun getPrimaryClip(value: String): Clip { calls++; pkg = value; return Clip() }
        fun setPrimaryClip(clip: Clip, value: String) { calls++; pkg = value }
    }
    class UserScoped {
        var got: List<Any?> = emptyList()
        fun getPrimaryClip(pkg: String, user: Int): Clip { got = listOf(pkg, user); return Clip() }
    }
    class Attributed {
        var got: List<Any?> = emptyList()
        fun getPrimaryClip(pkg: String, attribution: String?, user: Int): Clip { got = listOf(pkg, attribution, user); return Clip() }
    }
    class Modern {
        var got: List<Any?> = emptyList(); var count = 0
        fun setPrimaryClip(clip: Clip, pkg: String, attribution: String?, user: Int, device: Int) { count++; got = listOf(clip, pkg, attribution, user, device) }
    }
    private fun contract(receiver: Any, user: Int = 10) = ClipboardMethodContract(HukoriCallTarget(receiver, receiver.javaClass), Clip::class.java, "android", user, 0)
    @Test fun preparingNeverUsesSideEffectsAndLegacyCannotAliasAnotherUser() {
        val old = Old(); val binding = contract(old, 0); binding.read; binding.write
        assertEquals(0, old.calls)
        binding.write.invokeWithArguments(Clip()); assertEquals(1, old.calls); assertEquals("android", old.pkg)
        assertThrows(RuntimeException::class.java) { contract(old).read }
        assertEquals(1, old.calls)
    }
    @Test fun readOnlyAndWriteOnlyLayoutsArePreparedIndependently() {
        val user = UserScoped(); contract(user).read.invokeWithArguments(); assertEquals(listOf("android", 10), user.got)
        val attributed = Attributed(); contract(attributed).read.invokeWithArguments(); assertEquals(listOf("android", null, 10), attributed.got)
        val modern = Modern(); val binding = contract(modern); val write = binding.write
        assertEquals(0, modern.count); val clip = Clip(); write.invokeWithArguments(clip)
        assertEquals(listOf(clip, "android", null, 10, 0), modern.got)
        assertThrows(RuntimeException::class.java) { binding.read }
        assertEquals(1, modern.count)
    }
    class LegacyClear {
        var got: List<Any?> = emptyList()
        fun clearPrimaryClip(pkg: String) { got = listOf(pkg) }
    }
    class UserClear {
        var got: List<Any?> = emptyList()
        fun clearPrimaryClip(pkg: String, user: Int) { got = listOf(pkg, user) }
    }
    class AttributedClear {
        var got: List<Any?> = emptyList()
        fun clearPrimaryClip(pkg: String, attribution: String?, user: Int) { got = listOf(pkg, attribution, user) }
    }
    class DeviceClear {
        var got: List<Any?> = emptyList()
        fun clearPrimaryClip(pkg: String, attribution: String?, user: Int, device: Int) { got = listOf(pkg, attribution, user, device) }
    }
    @Test fun clearUsesExactUserAttributionAndDeviceLayoutsWithoutReadOrWriteMethods() {
        val legacy = LegacyClear()
        val legacyCall = contract(legacy, 0).clear
        assertTrue(legacy.got.isEmpty())
        assertThrows(RuntimeException::class.java) { contract(legacy, 10).clear }
        legacyCall.invokeWithArguments()
        assertEquals(listOf("android"), legacy.got)
        val scoped = UserClear()
        contract(scoped, 10).clear.invokeWithArguments()
        assertEquals(listOf("android", 10), scoped.got)
        val attributed = AttributedClear()
        contract(attributed, 11).clear.invokeWithArguments()
        assertEquals(listOf("android", null, 11), attributed.got)
        val device = DeviceClear()
        contract(device, 12).clear.invokeWithArguments()
        assertEquals(listOf("android", null, 12, 0), device.got)
    }

    class OldLock { var user = -1; fun isDeviceLocked(id: Int): Boolean { user = id; return true } }
    class NewLock { var got = -1 to -1; fun isDeviceLocked(id: Int, device: Int): Boolean { got = id to device; error("trust service failed") } }
    @Test fun lockQueriesKeepExplicitUserAndDoNotTurnFailureIntoFalse() {
        val old = OldLock(); val oldRoute = ClipboardUserAccess.locked(HukoriCallTarget(old, old.javaClass), 10)
        assertEquals(-1, old.user); assertEquals(true, oldRoute.invokeWithArguments()); assertEquals(10, old.user)
        val modern = NewLock(); val route = ClipboardUserAccess.locked(HukoriCallTarget(modern, modern.javaClass), 12)
        assertThrows(IllegalStateException::class.java) { route.invokeWithArguments() }
        assertEquals(12 to 0, modern.got)
    }

}
