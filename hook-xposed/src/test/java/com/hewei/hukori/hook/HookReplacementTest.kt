package com.hewei.hukori.hook

import io.github.libxposed.api.XposedInterface
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Executable
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HookReplacementTest {
    class Target { fun first() = 1; fun second() = 2 }
    private val first = Target::class.java.getDeclaredMethod("first")
    private val second = Target::class.java.getDeclaredMethod("second")
    private val callback = XposedInterface.Hooker { it.proceed() }
    private var receivedPriority:Int?=null
    private class Handle(private val target: Executable, private val key: String) : XposedInterface.HookHandle {
        var removals = 0; var replacements = 0
        var failRemove = false; var failReplace = false
        var observed: XposedInterface.Hooker? = null
        var removeWork: () -> Unit = {}
        override fun getExecutable() = target
        override fun getId() = key
        override fun unhook() { removals++; removeWork(); if (failRemove) error("unhook failed") }
        override fun replaceHook(callback: XposedInterface.Hooker): XposedInterface.HookHandle {
            replacements++
            if (failReplace) error("replace failed")
            observed = callback
            return Handle(target, key).also { it.observed = callback }
        }
    }
    private fun api(install: (Executable, String, XposedInterface.Hooker, XposedInterface.ExceptionMode?) -> XposedInterface.HookHandle): XposedInterface =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(XposedInterface::class.java)) { _, method, args ->
            check(method.name == "hook") { "unexpected API ${method.name}" }
            val target = args!![0] as Executable
            var id = ""; var mode: XposedInterface.ExceptionMode? = null
            Proxy.newProxyInstance(javaClass.classLoader, arrayOf(XposedInterface.HookBuilder::class.java)) { proxy, setter, values ->
                when (setter.name) {
                    "setId" -> { id = values!![0] as String; proxy }
                    "setPriority" -> {receivedPriority=values!![0] as Int;proxy}
                    "setExceptionMode" -> { mode = values!![0] as XposedInterface.ExceptionMode; proxy }
                    "intercept" -> install(target, id, values!![0] as XposedInterface.Hooker, mode)
                    else -> error("unexpected builder ${setter.name}")
                }
            }
        } as XposedInterface

    @Test fun explicitInputPriorityUsesTheSameSerializedOwnershipAndExceptionMode() {
        val replacement=HookReplacement(api{target,id,hook,mode->
            assertEquals(XposedInterface.PRIORITY_HIGHEST,receivedPriority)
            assertSame(callback,hook);assertEquals(XposedInterface.ExceptionMode.PASSTHROUGH,mode)
            Handle(target,id)
        })
        replacement.installAtPriority(first,"keys",XposedInterface.PRIORITY_HIGHEST,callback).unhook()
        assertEquals(0,replacement.pendingTargets)
    }

    @Test fun failedReplacementKeepsOwnershipAndSuccessfulReplacementDoesNotWrapCallback() {
        val old = Handle(first, "id").apply { failReplace = true }
        val replacement = HookReplacement(api { _, _, _, _ -> error("must replace") })
        replacement.inherit(listOf(old))
        assertThrows(IllegalStateException::class.java) { replacement.install(first, "id", callback) }
        assertEquals(1, replacement.retainedHandles)
        old.failReplace = false
        val next = replacement.install(first, "id", callback)
        assertSame(callback, old.observed)
        assertEquals(0, replacement.retainedHandles); assertEquals(0, old.removals)
        next.unhook(); next.unhook(); assertEquals(0, replacement.pendingTargets)
    }
    @Test fun allCleanupIsAttemptedAndFailedHandlesRemainForExplicitRetry() {
        val a = Handle(first, "a").apply { failRemove = true }
        val b = Handle(second, "b")
        val c = Handle(second, "c").apply { failRemove = true }
        val replacement = HookReplacement(api { _, _, _, _ -> error("unused") })
        replacement.inherit(listOf(a, b, c))
        val error = assertThrows(IllegalStateException::class.java) { replacement.cleanup() }
        assertEquals(1, error.suppressed.size); assertEquals(2, replacement.retainedHandles)
        assertEquals(listOf(1, 1, 1), listOf(a.removals, b.removals, c.removals))
        a.failRemove = false; c.failRemove = false
        replacement.removeRemaining(); assertEquals(0, replacement.retainedHandles)
        assertEquals(listOf(2, 1, 2), listOf(a.removals, b.removals, c.removals)); assertEquals(0, replacement.pendingTargets)
    }
    @Test fun blockingOneTargetDoesNotBlockAnotherAndLocksAreReleasedAfterFailure() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val active = AtomicInteger(); val maximum = AtomicInteger()
        val replacement = HookReplacement(api { target, id, received, mode ->
            assertSame(callback, received); assertEquals(XposedInterface.ExceptionMode.PASSTHROUGH, mode)
            if (target == first) {
                maximum.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                entered.countDown(); check(release.await(5, TimeUnit.SECONDS)); active.decrementAndGet()
            }
            Handle(target, id)
        })
        val pool = Executors.newFixedThreadPool(3)
        try {
            val a = pool.submit<XposedInterface.HookHandle> { replacement.install(first, "one", callback) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val waiting = pool.submit<XposedInterface.HookHandle> { replacement.install(first, "two", callback) }
            val independent = pool.submit<XposedInterface.HookHandle> { replacement.install(second, "three", callback) }
            independent.get(5, TimeUnit.SECONDS).unhook()
            release.countDown(); a.get(5, TimeUnit.SECONDS).unhook(); waiting.get(5, TimeUnit.SECONDS).unhook()
            assertEquals(1, maximum.get()); assertEquals(0, replacement.pendingTargets)
        } finally { release.countDown(); pool.shutdownNow() }
    }
    @Test fun managedUnhookFailureRetainsItsHandleAndRepeatedCyclesDoNotKeepLocks() {
        val handles = ArrayList<Handle>()
        val replacement = HookReplacement(api { target, id, _, _ -> Handle(target, id).also { handles += it } })
        repeat(100) {
            val handle = replacement.install(first, "id", callback)
            val raw = handles.last(); raw.failRemove = true
            assertThrows(IllegalStateException::class.java) { handle.unhook() }
            raw.failRemove = false; handle.unhook(); handle.unhook()
            assertEquals(2, raw.removals); assertEquals(0, replacement.pendingTargets)
        }
    }
    @Test fun inheritedHookFromAnotherLoaderIsNeverReplaced() {
        val name = Target::class.java.name
        val bytes = Target::class.java.getResourceAsStream("/" + name.replace('.', '/') + ".class")!!.use { it.readBytes() }
        val child = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(className: String, resolve: Boolean): Class<*> =
                if (className == name) findLoadedClass(className) ?: defineClass(className, bytes, 0, bytes.size)
                else super.loadClass(className, resolve)
        }
        val old = Handle(child.loadClass(name).getDeclaredMethod("first"), "id")
        var installed = 0
        val replacement = HookReplacement(api { target, id, _, _ -> installed++; Handle(target, id) })
        replacement.inherit(listOf(old)); replacement.install(first, "id", callback).unhook()
        assertEquals(1, installed); assertEquals(0, old.replacements)
        replacement.cleanup(); assertEquals(1, old.removals)
    }
    @Test fun constructorsUseSameReplacementAndCleanupContract() {
        val constructor = Target::class.java.getDeclaredConstructor()
        val old = Handle(constructor, "constructor")
        val replacement = HookReplacement(api { _, _, _, _ -> error("must replace") })
        replacement.inherit(listOf(old))
        val next = replacement.installConstructor(constructor, "constructor", callback)
        assertEquals(1, old.replacements); assertEquals(constructor, next.executable)
        next.unhook(); assertEquals(0, replacement.pendingTargets)
    }
}
