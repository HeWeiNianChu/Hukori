package com.hewei.hukori.hook

import android.graphics.Point
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.SparseArray
import android.view.SurfaceControl
import com.hewei.hukori.model.SystemBar
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** The production adapter calls host Android's real InsetsController/consumer implementation.
 * Surface allocation is Robolectric's shadow; this does not validate SurfaceFlinger or ART. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SystemBarNativeTargetTest {
    private val loader get() = javaClass.classLoader!!
    private fun type(name: String) = Class.forName(name, true, loader)
    private fun field(owner: String, name: String) = type(owner).getDeclaredField(name).apply { isAccessible = true }
    private val owner = "android.view.InsetsController"
    private fun fixture(test: (SystemBarNativeTarget, SystemBarNativeTarget.Instance, Any, MutableList<SurfaceControl>) -> Unit) {
        val hostType = type("android.view.InsetsController\$Host")
        val handler = Handler(Looper.getMainLooper())
        val host = Proxy.newProxyInstance(loader, arrayOf(hostType)) { _, method, args -> when (method.name) {
            "getHandler" -> handler
            "getRootViewTitle" -> "HukoriSystemBarTest"
            "getSystemBarsBehavior" -> 2
            "dispatchWindowInsetsAnimationStart" -> args!![1]
            "dispatchWindowInsetsAnimationProgress" -> args!![0]
            else -> when (method.returnType) { Boolean::class.javaPrimitiveType -> false; Int::class.javaPrimitiveType -> 0; else -> null }
        } }
        val engine = type(owner).getConstructor(hostType).newInstance(host)
        type(owner).getMethod("setAnimationsDisabled", Boolean::class.javaPrimitiveType).invoke(engine, true)
        type(owner).getMethod("hide", Int::class.javaPrimitiveType).invoke(engine, 3)
        val raw = type("android.view.InsetsState").getConstructor().newInstance()
        type("android.view.InsetsState").getMethod("setDisplayFrame", Rect::class.java).invoke(raw, Rect(0, 0, 400, 800))
        listOf(1 to 1, 2 to 2).forEach { (id, bar) ->
            val source = type("android.view.InsetsState").getMethod("getOrCreateSource", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType).invoke(raw, id, bar)
            type("android.view.InsetsSource").getMethod("setFrame", Rect::class.java).invoke(source,
                if (bar == 1) Rect(0, 0, 400, 24) else Rect(0, 776, 400, 800))
        }
        val adapter = SystemBarNativeTarget(SystemBarMembers(loader, { it }))
        assertTrue(adapter.available)
        val instance = SystemBarNativeTarget.Instance(Any(), engine)
        val surfaces = ArrayList<SurfaceControl>()
        try { test(adapter, instance, raw, surfaces) }
        finally {
            val closed = adapter.close(instance)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("Controller retirement must complete", closed.isDone && !closed.isCompletedExceptionally)
            surfaces.forEach { it.release() }
        }
    }
    private fun control(id: Int, bar: Int, surfaces: MutableList<SurfaceControl>): Any {
        val surface = SurfaceControl.Builder().setName("HukoriBar-$id").build().also { surfaces += it }
        val insets = type("android.graphics.Insets").getMethod("of", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType).invoke(null, 0, if (bar == 1) 24 else 0, 0, if (bar == 2) 24 else 0)
        return type("android.view.InsetsSourceControl").getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            SurfaceControl::class.java, Boolean::class.javaPrimitiveType, Point::class.java, type("android.graphics.Insets"))
            .newInstance(id, bar, surface, false, Point(), insets)
    }
    private fun consumers(engine: Any) = field(owner, "mSourceConsumers").get(engine) as SparseArray<*>
    private fun leash(control: Any): SurfaceControl = type("android.view.InsetsSourceControl").getMethod("getLeash").invoke(control) as SurfaceControl

    @Test fun replacementRevokesOldCopiesAndShowRevokesRemainingControls() = fixture { adapter, instance, raw, surfaces ->
        val status = control(1, 1, surfaces); val nav = control(2, 2, surfaces)
        adapter.controls(instance, raw, listOf(status, nav))
        val first = instance.copies.toList()
        assertEquals(2, first.size)
        assertEquals(false, adapter.stableController(instance.controller, SystemBar.STATUS) { true })
        assertEquals(false, adapter.stableController(instance.controller, SystemBar.NAVIGATION) { true })
        adapter.controls(instance, raw, listOf(status))
        assertTrue(first.all { !leash(it).isValid })
        assertTrue(surfaces.all { it.isValid })
        adapter.controls(instance, raw, emptyList())
        assertTrue(instance.copies.isEmpty())
        assertNull(adapter.stableController(instance.controller, SystemBar.STATUS) { true })
        assertNull(adapter.stableController(instance.controller, SystemBar.NAVIGATION) { true })
        assertTrue(surfaces.all { it.isValid })
    }

    @Test fun interruptedTransferClearsTemporaryMapAndReleasesOnlyOwnedCopies() = fixture { adapter, instance, raw, surfaces ->
        val status = control(1, 1, surfaces); val nav = control(2, 2, surfaces)
        adapter.controls(instance, raw, listOf(status))
        val old = instance.copies.single()
        // Reproduce the proven exception boundary: new control assigned to a consumer and
        // temporary map, previous control not released, second control not yet consumed.
        val copy = type("android.view.InsetsSourceControl").getConstructor(type("android.view.InsetsSourceControl"))
        val accepted = copy.newInstance(status); val orphan = copy.newInstance(nav)
        instance.copies += accepted; instance.copies += orphan; instance.transferFailed = true
        val consumer = consumers(instance.controller).get(1)
        field("android.view.InsetsSourceConsumer", "mSourceControl").set(consumer, accepted)
        @Suppress("UNCHECKED_CAST") val pending = field(owner, "mTmpControlArray").get(instance.controller) as SparseArray<Any>
        pending.put(1, accepted); pending.put(2, orphan)
        assertThrows(IllegalStateException::class.java) { adapter.controls(instance, raw, listOf(status)) }
        val closed = adapter.close(instance)
        assertFalse(closed.isDone)
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(closed.isCompletedExceptionally)
        assertTrue(instance.copies.isEmpty())
        assertEquals(0, pending.size())
        assertTrue(listOf(old, accepted, orphan).all { !leash(it).isValid })
        assertTrue(surfaces.all { it.isValid })
        assertSame(closed, adapter.close(instance))
    }

    @Test fun unusedTargetStillWaitsForMainQueueBeforeRetirement() = fixture { adapter, instance, _, _ ->
        val main = Handler(Looper.getMainLooper())
        var finished = false
        main.post { finished = true }
        val closed = adapter.close(instance)
        assertFalse(closed.isDone)
        assertThrows(IllegalStateException::class.java) { adapter.controls(instance, Any(), emptyList()) }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(finished)
        assertTrue(closed.isDone && !closed.isCompletedExceptionally)
    }

    @Test fun cancellationRetirementFollowsAnimationThenMainQueue() = fixture { adapter, instance, _, _ ->
        // Controlled runner reproduces Android's cancel -> animation -> main callback contract;
        // the actual InsetsController removes the runner and the production adapter fences both.
        val animationThread = android.os.HandlerThread("HukoriBarAnimationTest").apply { start() }
        val animationHandler = Handler(animationThread.looper)
        val staticHandler = field("android.view.InsetsAnimationThread", "sHandler")
        val previous = staticHandler.get(null)
        val order = java.util.concurrent.CopyOnWriteArrayList<String>()
        val animationEntered = java.util.concurrent.CountDownLatch(1)
        val allowAnimation = java.util.concurrent.CountDownLatch(1)
        val mainPosted = java.util.concurrent.CountDownLatch(1)
        val main = Handler(Looper.getMainLooper())
        val runnerType = type("android.view.InsetsAnimationControlRunner")
        val animation = type("android.view.WindowInsetsAnimation").getConstructor(Int::class.javaPrimitiveType,
            android.view.animation.Interpolator::class.java, Long::class.javaPrimitiveType).newInstance(1, null, 10L)
        val runner = Proxy.newProxyInstance(loader, arrayOf(runnerType)) { proxy, method, args -> when (method.name) {
            "cancel" -> {
                order += "cancel"
                animationHandler.post {
                    animationEntered.countDown()
                    check(allowAnimation.await(3, java.util.concurrent.TimeUnit.SECONDS))
                    order += "animation"
                    main.post { order += "main" }; mainPosted.countDown()
                }
                null
            }
            "getTypes", "getControllingTypes", "getAnimationType" -> 1
            "getAnimation" -> animation
            "equals" -> proxy === args!![0]
            "hashCode" -> System.identityHashCode(proxy)
            else -> when (method.returnType) { Boolean::class.javaPrimitiveType -> false; Int::class.javaPrimitiveType -> 0; else -> null }
        } }
        @Suppress("UNCHECKED_CAST") val active = field(owner, "mRunningAnimations").get(instance.controller) as MutableList<Any>
        active += type("$owner\$RunningAnimation").getDeclaredConstructor(runnerType, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.newInstance(runner, 1)
        try {
            staticHandler.set(null, animationHandler)
            val closed = adapter.close(instance)
            assertFalse(closed.isCompletedExceptionally)
            assertTrue(animationEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(closed.isDone)
            allowAnimation.countDown()
            assertTrue(mainPosted.await(2, java.util.concurrent.TimeUnit.SECONDS))
            val fencePosted = java.util.concurrent.CountDownLatch(1)
            animationHandler.post { fencePosted.countDown() }
            assertTrue(fencePosted.await(2, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(closed.isDone)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("cancel", "animation", "main"), order)
            assertTrue(closed.isDone && !closed.isCompletedExceptionally)
            assertTrue(active.isEmpty())
        } finally {
            allowAnimation.countDown(); staticHandler.set(null, previous)
            animationThread.quitSafely(); animationThread.join(3000)
            assertFalse(animationThread.isAlive)
        }
    }
}
