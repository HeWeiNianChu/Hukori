package com.hewei.hukori.hook

import android.content.res.Configuration
import android.graphics.Insets
import android.graphics.Rect
import android.util.SparseArray
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.SystemBarRequests
import io.github.libxposed.api.XposedInterface
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import java.lang.invoke.MethodHandles
import java.lang.reflect.Executable
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.function.BiConsumer

/** Uses Android's actual provider/frame/visibility methods; no WindowManagerService is started. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class SystemBarGestureSourcesTest {
    private val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
        .apply { isAccessible = true }.get(null) as sun.misc.Unsafe
    private val loader = javaClass.classLoader!!
    private fun allocate(name: String) = unsafe.allocateInstance(Class.forName(name, true, loader))
    private fun field(target: Any, name: String) = generateSequence(target.javaClass as Class<*>?) { it.superclass }
        .firstNotNullOf { type -> type.declaredFields.singleOrNull { it.name == name } }.apply { isAccessible = true }
    private fun set(target: Any, name: String, value: Any?) { field(target, name).set(target, value) }
    private fun get(target: Any, name: String): Any? = field(target, name).get(target)
    private fun invoke(method: Method, receiver: Any?, vararg args: Any?): Any? = try {
        method.apply { isAccessible = true }.invoke(receiver, *args)
    } catch (e: InvocationTargetException) { throw e.targetException }
    private fun call(target: Any, name: String, vararg args: Any?): Any? = invoke(target.javaClass.declaredMethods
        .single { it.name == name && it.parameterCount == args.size }, target, *args)

    private inner class Fixture : AutoCloseable {
        val b = SystemBarWindowBindings(SystemBarMembers(loader, { it }))
        val windows = unsafe.allocateInstance(SystemBarWindows::class.java)
        val dc = allocate(SystemBarWindowBindings.DC)
        val policy = allocate(SystemBarWindowBindings.DP)
        val controller = allocate(SystemBarWindowBindings.ISC)
        val insetsPolicy = allocate(SystemBarWindowBindings.IP)
        val requests = SystemBarRequests()
        val sources = SparseArray<Any>()
        val raw = Class.forName("android.view.InsetsState", true, loader).getConstructor().newInstance()
        val connection = SystemBarUiConnection({}, {})
        val queue = ArrayDeque<Runnable>()
        val tasks = SystemBarTasks({ queue.add(it); true }, { queue.remove(it) })
        val slot: Any
        val slots = HashMap<Int, Any>()
        var selectedUser = 0
        var proceeded = 0
        val bounds = Rect(0, 0, 1440, 3120)
        init {
            // Keyguard and animation services are outside these source tests. Their normal fallback
            // reads the slot's immutable UI state; real provider/window methods remain in use.
            set(b, "isKeyguard", null); set(b, "isOccluded", null); set(b, "animation", null)
            set(dc, "mDisplayId", 0); set(dc, "mDisplayPolicy", policy)
            set(dc, "mInsetsStateController", controller); set(dc, "mInsetsPolicy", insetsPolicy)
            set(policy, "mDisplayContent", dc); set(controller, "mDisplayContent", dc)
            val providerField = field(controller, "mProviders")
            providerField.set(controller, if (providerField.type == SparseArray::class.java) sources
                else android.util.ArrayMap<Int, Any>())
            set(controller, "mState", raw)
            set(insetsPolicy, "mDisplayContent", dc)
            b.showingTransient?.takeIf { !it.type.isPrimitive }?.let { transient ->
                transient.set(insetsPolicy, transient.type.getConstructor().newInstance())
            }
            set(windows, "b", b); set(windows, "lock", Any()); set(windows, "user", { selectedUser })
            set(windows, "requests", requests); set(windows, "slots", slots)
            set(windows, "writing", ThreadLocal.withInitial { false })
            set(windows, "nativeInsets", ThreadLocal.withInitial { false })
            set(windows, "legacyDisplay", ThreadLocal<Any?>())
            set(windows, "ui", connection); set(windows, "tasks", tasks)
            set(windows, "animationOwners", emptyList<Any>())
            // The field is added by the fix; allowing its absence runs this regression on baseline.
            windows.javaClass.declaredFields.singleOrNull { it.name == "adjustingSource" }?.apply { isAccessible = true }
                ?.set(windows, ThreadLocal<Boolean>())
            val type = Class.forName("com.hewei.hukori.hook.SystemBarWindows\$Slot", true, loader)
            slot = type.declaredConstructors.single().apply { isAccessible = true }
                .newInstance(0, dc, SystemBarUiState(0, 0, 0, 0, false, false, false, false, false, session = 1))
            slots[0] = slot
        }
        fun window(bar: SystemBar? = null): Any = allocate(SystemBarWindowBindings.WS).also { win ->
            set(win, "mDisplayContent", dc); set(win, "mHasSurface", true)
            set(win, "mAttrs", android.view.WindowManager.LayoutParams().apply {
                type = when (bar) { SystemBar.STATUS -> 2000; SystemBar.NAVIGATION -> 2019; null -> 1 }
            })
            set(win, "mPolicyVisibility", 2) // This user's policy hides the bar; window still has a surface.
            set(win, "mToken", allocate(SystemBarWindowBindings.WM + "WindowToken"))
            val session = allocate(SystemBarWindowBindings.WM + "Session")
            set(session, "mPid", android.os.Process.myPid())
            set(win, "mSession", session)
            val configuration = Configuration()
            val wc = get(configuration, "windowConfiguration")!!
            call(wc, "setBounds", bounds)
            set(win, "mFullConfiguration", configuration); set(win, "mReturnBounds", Rect())
            val frames = allocate(SystemBarWindowBindings.WM + "WindowFrames")
            set(frames, "mFrame", Rect(bounds)); set(win, "mWindowFrames", frames)
            set(win, "mGivenContentInsets", Rect())
            if (b.providerSourceFrame == null) set(win, "mGivenVisibleInsets", Rect())
            if (bar != null) (if (bar == SystemBar.STATUS) b.statusWindow else b.navWindow).set(policy, win)
            @Suppress("UNCHECKED_CAST") val applied = get(slot, "applied") as MutableMap<Any, Boolean>
            applied[win] = false
        }
        fun request(bar: SystemBar, mode: SystemBarMode = SystemBarMode.HIDE) {
            requests.put(0, 0, bar, mode, SystemBarSpec())
            call(windows, "uiControl", slot) // Avoid unrelated SystemUI IPC during post-layout tests.
        }
        fun provider(win: Any, type: Int, frame: Rect, clientVisible: Boolean = true, target: Any? = null): Any {
            val sourceClass = Class.forName("android.view.InsetsSource", true, loader)
            val source = if (b.insets.publicTypes) sourceClass
                .getConstructor(Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                .newInstance(100 + sources.size(), type)
            else {
                // Android 11/12 encode top/bottom gesture sources as internal source IDs.
                val name = when (type) { 1 -> "ITYPE_STATUS_BAR"; 2 -> "ITYPE_NAVIGATION_BAR"
                    else -> if (frame.top == 0) "ITYPE_TOP_GESTURES" else "ITYPE_BOTTOM_GESTURES" }
                val internal = raw.javaClass.getDeclaredField(name).apply { isAccessible = true }.getInt(null)
                sourceClass.getConstructor(Int::class.javaPrimitiveType).newInstance(internal)
            }
            b.insets.restoreFrame(source, frame)
            b.insets.visibility(source, clientVisible)
            call(raw, "addSource", source)
            return (target ?: allocate(SystemBarWindowBindings.ISP)).also { provider ->
                b.providerSource.set(provider, source); b.providerWindow.set(provider, win)
                b.providerDisplay.set(provider, dc); b.providerClient.setBoolean(provider, clientVisible)
                b.providerServer.setBoolean(provider, true)
                b.providerSourceFrame?.set(provider, Rect(frame))
                set(provider, "mTmpRect", Rect()); set(provider, "mStateController", controller)
                (b.frame.invoke(win) as Rect).set(frame)
                val id = sources.size()
                sources.put(id, provider)
                @Suppress("UNCHECKED_CAST")
                val map = get(controller, "mProviders") as? MutableMap<Int, Any>
                map?.put(id, provider)
            }
        }
        fun nestedProvider(): Any {
            // Simulate framework delivery of nested hooks while preserving actual Android method
            // bodies via invokespecial; no second implementation of the provider algorithm.
            val name = "com/android/server/wm/HukoriNestedGestureProvider"
            val parent = SystemBarWindowBindings.ISP.replace('.', '/')
            val type = try { Class.forName(name.replace('/', '.'), false, loader) } catch (_: ClassNotFoundException) {
                val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
                writer.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC, name, null, parent, null)
                writer.visitField(Opcodes.ACC_PUBLIC, "callback", "Ljava/util/function/BiConsumer;", null, null).visitEnd()
                for ((method, descriptor, native) in listOf(
                    Triple("setServerVisible", "(Z)V", "nativeServerVisible"),
                    Triple("updateVisibility", "()V", "nativeVisibility"),
                )) {
                    writer.visitMethod(Opcodes.ACC_PUBLIC, method, descriptor, null, null).apply {
                        visitCode(); visitVarInsn(Opcodes.ALOAD, 0)
                        visitFieldInsn(Opcodes.GETFIELD, name, "callback", "Ljava/util/function/BiConsumer;")
                        visitLdcInsn(method)
                        if (descriptor == "(Z)V") {
                            visitVarInsn(Opcodes.ILOAD, 1)
                            visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false)
                        } else visitInsn(Opcodes.ACONST_NULL)
                        visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/function/BiConsumer", "accept", "(Ljava/lang/Object;Ljava/lang/Object;)V", true)
                        visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
                    }
                    writer.visitMethod(Opcodes.ACC_PUBLIC, native, descriptor, null, null).apply {
                        visitCode(); visitVarInsn(Opcodes.ALOAD, 0)
                        if (descriptor == "(Z)V") visitVarInsn(Opcodes.ILOAD, 1)
                        visitMethodInsn(Opcodes.INVOKESPECIAL, parent, method, descriptor, false)
                        visitInsn(Opcodes.RETURN); visitMaxs(0, 0); visitEnd()
                    }
                }
                writer.visitEnd()
                val lookup = MethodHandles.privateLookupIn(Class.forName(SystemBarWindowBindings.ISP, true, loader), MethodHandles.lookup())
                MethodHandles.Lookup::class.java.getMethod("defineClass", ByteArray::class.java)
                    .invoke(lookup, writer.toByteArray()) as Class<*>
            }
            return unsafe.allocateInstance(type)
        }
        fun hook(id: String, receiver: Any, args: List<Any?> = emptyList(), body: ((Array<out Any?>) -> Any?)? = null): Any? {
            val method = requireNotNull(b.hooks[id])
            val original: (Array<out Any?>) -> Any? = body ?: { actual -> invoke(method, receiver, *actual) }
            val chain = object : XposedInterface.Chain {
                override fun getExecutable(): Executable = method
                override fun getThisObject(): Any = receiver
                override fun getArgs(): List<Any?> = args
                override fun getArg(index: Int): Any? = args[index]
                override fun proceed(): Any? { proceeded++; return original(args.toTypedArray()) }
                override fun proceed(actual: Array<out Any?>): Any? { proceeded++; return original(actual) }
                override fun proceedWith(receiver: Any): Any? = error("receiver changed")
                override fun proceedWith(receiver: Any, actual: Array<out Any?>): Any? = error("receiver changed")
            }
            return call(windows, "intercept", id, chain)
        }
        fun frame(provider: Any) = b.insets.frame(requireNotNull(b.providerSource.get(provider)))
        fun visible(provider: Any) = b.insets.visible(requireNotNull(b.providerSource.get(provider)))
        fun edge(provider: Any): Insets = call(requireNotNull(b.providerSource.get(provider)), "calculateInsets", bounds, false) as Insets
        fun layout(provider: Any) { hook("providerPostLayout", provider) }
        override fun close() {
            val failure = get(slot, "failure")
            tasks.close(); connection.close(); assertTrue(connection.awaitClosed(1000))
            assertNull("source adjustment must not fail or queue recovery", failure)
            assertTrue(queue.isEmpty())
        }
    }

    @Test fun providerLayoutKeepsBothGestureEdgesAndRemovesOnlyClientBarReservation() = Fixture().use { f ->
        for (bar in SystemBar.entries) {
            val win = f.window(bar); f.request(bar)
            val barFrame = if (bar == SystemBar.STATUS) Rect(0, 0, 1440, 136) else Rect(0, 3033, 1440, 3120)
            val gestureFrame = if (bar == SystemBar.STATUS) Rect(0, 0, 1440, 179) else Rect(0, 3005, 1440, 3120)
            val barSource = f.provider(win, if (bar == SystemBar.STATUS) 1 else 2, barFrame, false)
            val gesture = f.provider(win, 32, gestureFrame)
            f.layout(barSource); f.layout(gesture)
            assertTrue("native server availability must survive policy hiding", f.b.providerServer.getBoolean(gesture))
            assertTrue(f.visible(gesture)); assertEquals(gestureFrame, f.frame(gesture))
            assertTrue(if (bar == SystemBar.STATUS) f.edge(gesture).top > 0 else f.edge(gesture).bottom > 0)
            assertFalse(f.visible(barSource)); assertEquals(barFrame, f.frame(barSource))
            val delivered = f.b.insets.adjust(f.raw, true, true, false)
            assertFalse(f.b.insets.reserve(delivered, bar))
            assertTrue("deep client copies must not erase the gesture host", f.visible(gesture))
            assertEquals(gestureFrame, f.frame(gesture))
        }
    }

    @Test @Config(sdk = [30, 31])
    fun legacyProviderRecomputesCurrentGeometryWithoutRevivingThePreviousOrientation() = Fixture().use { f ->
        assertNull(f.b.providerSourceFrame)
        assertEquals(0, f.b.updateSourceFrame!!.parameterCount)
        val win = f.window(SystemBar.STATUS); f.request(SystemBar.STATUS)
        if (f.b.hooks.getValue("statusTarget").parameterCount == 1) {
            val target = Any()
            @Suppress("UNCHECKED_CAST") val targets = get(f.slot, "targets") as MutableMap<SystemBar, Any>
            targets[SystemBar.STATUS] = target
            assertSame(target, f.hook("statusTarget", f.insetsPolicy, listOf(win)) { win })
        }
        val gesture = f.provider(win, 32, Rect(0, 0, 1440, 179))
        f.layout(gesture)
        assertTrue("type=${f.b.insets.type(f.b.providerSource.get(gesture))} " +
            "server=${f.b.providerServer.getBoolean(gesture)} client=${f.b.providerClient.getBoolean(gesture)} " +
            "available=${f.b.available.invoke(win)} frame=${f.frame(gesture)}", f.visible(gesture))
        assertEquals(179, f.edge(gesture).top)
        // A new layout must be read from WindowState, even when the old source was non-empty.
        val current = Rect(0, 0, 3120, 96)
        (f.b.frame.invoke(win) as Rect).set(current)
        f.hook("postLayout", f.controller) { invoke(f.b.providerPostLayout, gesture) }
        assertTrue(f.visible(gesture)); assertEquals(current, f.frame(gesture))
        (f.b.frame.invoke(win) as Rect).setEmpty()
        f.layout(gesture)
        assertTrue(f.frame(gesture).isEmpty)
        set(win, "mHasSurface", false)
        f.layout(gesture)
        assertFalse(f.visible(gesture)); assertTrue(f.frame(gesture).isEmpty)
    }

    @Test fun controllerPostLayoutRepairsFinalStateWhenNestedProviderHooksAreNotDispatched() = Fixture().use { f ->
        val win = f.window(SystemBar.STATUS); f.request(SystemBar.STATUS)
        val gesture = f.provider(win, 32, Rect(0, 0, 1440, 179))
        val marker = Any()
        assertSame(marker, f.hook("postLayout", f.controller) {
            invoke(f.b.providerPostLayout, gesture) // Android original, deliberately no nested hook.
            assertFalse(f.visible(gesture)); marker
        })
        assertTrue(f.visible(gesture)); assertEquals(179, f.edge(gesture).top)
        assertEquals(1, f.proceeded)
    }

    @Test fun barWindowLayoutRepairsSourcesBeforeNativeGestureHostSelection() = Fixture().use { f ->
        val win = f.window(SystemBar.STATUS); f.request(SystemBar.STATUS)
        val gesture = f.provider(win, 32, Rect(0, 0, 1440, 179))
        val marker = Any()
        assertSame(marker, f.hook("layoutWindow", f.policy, listOf(win, null, null)) {
            invoke(f.b.setServerVisible, gesture, false); marker
        })
        assertEquals(179, f.edge(gesture).top)
        assertEquals(1, f.proceeded)
    }

    @Test fun nestedNativeVisibilityCallsProceedOnceAndReleaseReentrancyAfterFailure() = Fixture().use { f ->
        val win = f.window(SystemBar.STATUS); f.request(SystemBar.STATUS)
        val gesture = f.provider(win, 32, Rect(0, 0, 1440, 179), target = f.nestedProvider())
        val nativeServer = gesture.javaClass.getDeclaredMethod("nativeServerVisible", Boolean::class.javaPrimitiveType)
        val nativeVisibility = gesture.javaClass.getDeclaredMethod("nativeVisibility")
        var nativeCalls = 0
        var fail = false
        val original = IllegalArgumentException("native setter failure")
        set(gesture, "callback", BiConsumer<String, Any?> { name, value ->
            nativeCalls++
            assertTrue("repair must scope all nested source calls", (get(f.windows, "adjustingSource") as ThreadLocal<*>).get() == true)
            if (name == "setServerVisible") f.hook("serverVisible", gesture, listOf(value)) { args ->
                if (fail) throw original
                invoke(nativeServer, gesture, *args)
            } else f.hook("sourceVisibility", gesture) { invoke(nativeVisibility, gesture) }
        })
        f.b.providerServer.setBoolean(gesture, false)
        call(f.windows, "adjustSource", f.slot, gesture)
        assertTrue(f.visible(gesture)); assertEquals(2, nativeCalls); assertEquals(2, f.proceeded)
        assertNull((get(f.windows, "adjustingSource") as ThreadLocal<*>).get())
        // Stable callbacks must not write the native source again.
        repeat(20) { call(f.windows, "adjustSource", f.slot, gesture) }
        assertEquals(2, nativeCalls)
        f.b.providerServer.setBoolean(gesture, false); fail = true
        val thrown = assertThrows(InvocationTargetException::class.java) { call(f.windows, "adjustSource", f.slot, gesture) }
        assertSame(original, thrown.targetException)
        assertNull((get(f.windows, "adjustingSource") as ThreadLocal<*>).get())
        fail = false
        call(f.windows, "adjustSource", f.slot, gesture)
        assertTrue(f.visible(gesture)); assertEquals(5, nativeCalls)
    }

    @Test fun absentSurfaceExitAndDestructionNeverResurrectBarOrGestureGeometry() = Fixture().use { f ->
        for ((property, value) in listOf("mHasSurface" to false, "mAnimatingExit" to true, "mDestroying" to true)) {
            val win = f.window(SystemBar.STATUS); f.request(SystemBar.STATUS); set(win, property, value)
            for (type in listOf(1, 32)) {
                val provider = f.provider(win, type, Rect(0, 0, 1440, 136))
                f.layout(provider)
                assertFalse(f.b.providerServer.getBoolean(provider)); assertFalse(f.visible(provider))
                assertTrue("unavailable $property/$type must not restore a cached frame", f.frame(provider).isEmpty)
            }
        }
    }

    @Test fun currentEmptyFrameAndClientHiddenGestureRemainEmptyOrInvisible() = Fixture().use { f ->
        val win = f.window(SystemBar.STATUS); f.request(SystemBar.STATUS)
        val bar = f.provider(win, 1, Rect(0, 0, 1440, 136))
        f.layout(bar)
        (f.b.providerSourceFrame!!.get(bar) as Rect).setEmpty()
        f.layout(bar)
        assertTrue("a current empty native frame wins over previous geometry", f.frame(bar).isEmpty)
        val gesture = f.provider(win, 32, Rect(0, 0, 1440, 179), false)
        f.layout(gesture)
        assertTrue(f.b.providerServer.getBoolean(gesture)); assertFalse(f.visible(gesture))
    }

    @Test fun unrelatedOwnersAndNonGestureTypesKeepAndroidVisibility() = Fixture().use { f ->
        val bar = f.window(SystemBar.STATUS); f.request(SystemBar.STATUS)
        for ((win, type) in listOf(f.window() to 32, bar to 64, bar to 8, bar to 2)) {
            val provider = f.provider(win, type, Rect(0, 0, 1440, 136))
            f.layout(provider)
            assertFalse(f.b.providerServer.getBoolean(provider)); assertFalse(f.visible(provider))
            assertTrue(f.frame(provider).isEmpty)
        }
    }

    @Test fun pausedRequestAndLateCallbacksDoNotMaintainSources() = Fixture().use { f ->
        val win = f.window(SystemBar.STATUS); f.request(SystemBar.STATUS)
        val provider = f.provider(win, 32, Rect(0, 0, 1440, 179))
        f.layout(provider); assertTrue(f.visible(provider))
        set(f.slot, "ui", (get(f.slot, "ui") as SystemBarUiState).copy(lockscreen = true))
        f.layout(provider); assertFalse(f.visible(provider))
        set(f.slot, "ui", (get(f.slot, "ui") as SystemBarUiState).copy(lockscreen = false))
        f.layout(provider); assertTrue(f.visible(provider))
        f.requests.clear()
        f.layout(provider); assertFalse(f.visible(provider))
        f.request(SystemBar.STATUS); f.layout(provider); assertTrue(f.visible(provider))
        set(f.slot, "retiring", true)
        f.layout(provider); assertFalse(f.visible(provider))
        set(f.slot, "retiring", false); f.layout(provider); assertTrue(f.visible(provider))
        f.selectedUser = 10
        f.layout(provider); assertFalse(f.visible(provider))
        f.selectedUser = 0; f.layout(provider); assertTrue(f.visible(provider))
        set(f.windows, "closing", true)
        f.layout(provider); assertFalse(f.visible(provider))
    }

    @Test fun showingAgainAndReplacingTheWindowStopOverridingTheOldProviders() = Fixture().use { f ->
        val win = f.window(SystemBar.NAVIGATION); f.request(SystemBar.NAVIGATION)
        val gesture = f.provider(win, 16, Rect(0, 0, 108, 3120))
        f.layout(gesture); assertEquals(108, f.edge(gesture).left)
        f.request(SystemBar.NAVIGATION, SystemBarMode.SHOW)
        set(win, "mPolicyVisibility", 3)
        f.layout(gesture); assertTrue(f.visible(gesture))
        f.request(SystemBar.NAVIGATION); set(win, "mPolicyVisibility", 2)
        f.window(SystemBar.NAVIGATION)
        f.layout(gesture); assertFalse(f.visible(gesture)); assertTrue(f.frame(gesture).isEmpty)
    }

    @Test fun originalFailureIsNotRetriedOrReplacedBySourceRepair() = Fixture().use { f ->
        val win = f.window(SystemBar.STATUS); f.request(SystemBar.STATUS)
        val provider = f.provider(win, 32, Rect(0, 0, 1440, 179))
        val original = IllegalStateException("platform layout failed")
        assertSame(original, assertThrows(IllegalStateException::class.java) {
            f.hook("providerPostLayout", provider) { throw original }
        })
        assertEquals(1, f.proceeded)
        assertTrue(f.visible(provider))
    }
}
