package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class HukoriPointerListenerCallsTest {
    interface Listener
    private val listener = object : Listener {}
    class Lock
    class Dispatcher { @JvmField val mListeners = arrayListOf<Listener>() }
    class Display(private val lock: Lock) {
        @JvmField val mPointerEventDispatcher = Dispatcher()
        var adds = 0; var removes = 0; var failAdd = false; var failRemove = false
        fun registerPointerEventListener(value: Listener) {
            assertTrue(Thread.holdsLock(lock)); assertEquals(1, Migrated.depth)
            synchronized(mPointerEventDispatcher.mListeners) { mPointerEventDispatcher.mListeners += value }
            adds++
            if (failAdd) error("partial-register")
        }
        fun unregisterPointerEventListener(value: Listener) {
            assertTrue(Thread.holdsLock(lock)); assertEquals(1, Migrated.depth)
            removes++
            if (failRemove) error("remove-failed")
            synchronized(mPointerEventDispatcher.mListeners) { check(mPointerEventDispatcher.mListeners.remove(value)) }
        }
    }
    class Root(private val lock: Lock) {
        var display: Display? = Display(lock)
        fun getDisplayContent(id: Int): Display? {
            assertTrue(Thread.holdsLock(lock)); assertEquals(1, Migrated.depth)
            return display.takeIf { id == 7 }
        }
    }
    class Migrated {
        @JvmField val mGlobalLock = Lock()
        @JvmField val mRoot = Root(mGlobalLock)
        companion object {
            var depth = 0; var boosts = 0; var resets = 0; var failReset = false
            @JvmStatic fun boostPriorityForLockedSection() { depth++; boosts++ }
            @JvmStatic fun resetPriorityAfterLockedSection() {
                depth--; resets++
                if (failReset) error("reset-failed")
            }
        }
    }
    class Modern {
        var adds = 0; var removes = 0; var display = -1
        fun registerPointerEventListener(value: Listener, id: Int) { adds++; display = id }
        fun unregisterPointerEventListener(value: Listener, id: Int) { removes++; assertEquals(display, id) }
    }
    class Old {
        var adds = 0; var removes = 0
        fun registerPointerEventListener(value: Listener) { adds++ }
        fun unregisterPointerEventListener(value: Listener) { removes++ }
    }
    class WrongReturn {
        var adds = 0
        fun registerPointerEventListener(value: Listener, id: Int): Boolean { adds++; return true }
        fun unregisterPointerEventListener(value: Listener, id: Int) {}
    }
    @Before fun reset() { Migrated.depth = 0; Migrated.boosts = 0; Migrated.resets = 0; Migrated.failReset = false }
    private fun type(name: String): Class<*> = when (name.substringAfterLast('.')) {
        "RootWindowContainer" -> Root::class.java
        "DisplayContent" -> Display::class.java
        "PointerEventDispatcher" -> Dispatcher::class.java
        "WindowManagerGlobalLock" -> Lock::class.java
        else -> throw ClassNotFoundException(name)
    }
    private fun calls(service: Any) = requireNotNull(HukoriPointerListenerCalls.resolve(service, service.javaClass, Listener::class.java, ::type))
    private fun balanced() { assertEquals(0, Migrated.depth); assertEquals(Migrated.boosts, Migrated.resets) }

    @Test fun wrappersPrepareWithoutRegisteringAndLegacyIsDefaultDisplayOnly() {
        val modern = Modern(); val next = calls(modern).forDisplay(7)
        assertEquals(0, modern.adds); next.add(listener); next.remove(listener)
        assertEquals(1, modern.adds); assertEquals(1, modern.removes); assertEquals(7, modern.display)
        val old = Old(); val binding = calls(old)
        assertThrows(IllegalArgumentException::class.java) { binding.forDisplay(7) }
        assertEquals(0, old.adds)
        val original = binding.forDisplay(0); original.add(listener); original.remove(listener)
        assertEquals(1, old.adds); assertEquals(1, old.removes)
    }
    @Test fun wrongSignatureDoesNotProbeTheActionOrAcceptAMismatchedFieldOwner() {
        val wrong = WrongReturn()
        assertNull(HukoriPointerListenerCalls.resolve(wrong, wrong.javaClass, Listener::class.java, ::type))
        assertEquals(0, wrong.adds)
        val service = Migrated()
        assertNull(HukoriPointerListenerCalls.resolve(service, service.javaClass, Listener::class.java) { Any::class.java })
        assertEquals(0, service.mRoot.display!!.adds); balanced()
    }
    @Test fun migratedRegistrationUsesTheSameDisplayAndPairedPriorityScope() {
        val service = Migrated(); val display = service.mRoot.display!!
        val registration = calls(service).forDisplay(7)
        assertEquals(0, display.adds); balanced()
        registration.add(listener); assertSame(listener, display.mPointerEventDispatcher.mListeners.single())
        registration.remove(listener); assertTrue(display.mPointerEventDispatcher.mListeners.isEmpty())
        assertEquals(1, display.removes); balanced()
    }
    @Test fun aDisplayReplacedBeforeRegistrationNeverReceivesTheOldPreparedListener() {
        val service = Migrated(); val original = service.mRoot.display!!
        val registration = calls(service).forDisplay(7)
        val replacement = Display(service.mGlobalLock); service.mRoot.display = replacement
        assertEquals("目标显示屏已替换", assertThrows(IllegalStateException::class.java) { registration.add(listener) }.message)
        assertEquals(0, original.adds); assertEquals(0, replacement.adds)
        registration.remove(listener); balanced()
    }
    @Test fun closeAfterDisplayReplacementRetiresTheOriginalAndLeavesTheReplacementAlone() {
        val service = Migrated(); val original = service.mRoot.display!!
        val registration = calls(service).forDisplay(7); registration.add(listener)
        val replacement = Display(service.mGlobalLock); service.mRoot.display = replacement
        registration.remove(listener)
        assertEquals(1, original.removes); assertEquals(0, replacement.removes)
        assertTrue(original.mPointerEventDispatcher.mListeners.isEmpty()); balanced()
    }
    @Test fun partialRegistrationRetainsTheExactHandleForCleanupWithoutRetryingAdd() {
        val service = Migrated(); val display = service.mRoot.display!!; display.failAdd = true
        val registration = calls(service).forDisplay(7)
        assertEquals("partial-register", assertThrows(IllegalStateException::class.java) { registration.add(listener) }.message)
        assertSame(listener, display.mPointerEventDispatcher.mListeners.single())
        registration.remove(listener)
        assertEquals(1, display.adds); assertEquals(1, display.removes); balanced()
    }
    @Test fun failedRemovalKeepsTheListenerUntilExplicitCleanupAndDisposedListsNeedNoSecondRemoval() {
        val service = Migrated(); val display = service.mRoot.display!!
        val registration = calls(service).forDisplay(7); registration.add(listener); display.failRemove = true
        assertEquals("remove-failed", assertThrows(IllegalStateException::class.java) { registration.remove(listener) }.message)
        assertSame(listener, display.mPointerEventDispatcher.mListeners.single()); balanced()
        display.failRemove = false; registration.remove(listener); assertEquals(2, display.removes)
        registration.add(listener)
        synchronized(display.mPointerEventDispatcher.mListeners) { display.mPointerEventDispatcher.mListeners.clear() }
        registration.remove(listener); registration.remove(listener)
        assertEquals(2, display.removes); balanced()
    }
    @Test fun missingDisplaysBalancePriorityAndCleanupErrorsDoNotHideTheOriginalFailure() {
        val service = Migrated()
        assertEquals("目标显示屏不存在", assertThrows(IllegalStateException::class.java) { calls(service).forDisplay(9) }.message)
        balanced()
        val registration = calls(service).forDisplay(7)
        service.mRoot.display!!.failAdd = true; Migrated.failReset = true
        val error = assertThrows(IllegalStateException::class.java) { registration.add(listener) }
        assertEquals("partial-register", error.message); assertEquals("reset-failed", error.suppressed.single().message)
        balanced(); Migrated.failReset = false; registration.remove(listener)
    }
}
