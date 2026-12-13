package com.hewei.hukori.hook

import com.hewei.hukori.model.NotificationPanels
import com.hewei.hukori.runtime.CapabilityUnavailable
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.Type

/** Executable registry fixtures, using the exact Android 10/17 links recorded in the sample survey. */
class NotificationPanelBindingsTest {
    private val base = "com.android.systemui."
    private class FixtureLoader(parent: ClassLoader) : ClassLoader(parent) {
        fun define(name: String, fields: List<Pair<String, String>>, methods: Map<String, String> = emptyMap()): Class<*> {
            val owner = name.replace('.', '/')
            val w = ClassWriter(ClassWriter.COMPUTE_MAXS)
            w.visit(V17, ACC_PUBLIC, owner, null, "java/lang/Object", null)
            fields.forEach { (n, d) -> w.visitField(ACC_PUBLIC or (if (n == "sDependency") ACC_STATIC else 0), n, d, null, null).visitEnd() }
            w.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode(); visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                visitInsn(RETURN); visitMaxs(0, 0); visitEnd()
            }
            methods.forEach { (signature, resultField) ->
                val method = signature.substringBefore('('); val desc = signature.substring(method.length)
                w.visitMethod(ACC_PUBLIC, method, desc, null, null).apply {
                    visitCode()
                    if (resultField.isNotEmpty()) {
                        visitVarInsn(ALOAD, 0)
                        visitFieldInsn(GETFIELD, owner, resultField, fields.single { it.first == resultField }.second)
                        visitInsn(when (Type.getReturnType(desc).sort) { Type.BOOLEAN -> IRETURN; Type.FLOAT -> FRETURN; else -> ARETURN })
                    } else {
                        visitVarInsn(ALOAD, 0); visitInsn(DUP); visitFieldInsn(GETFIELD, owner, "calls", "I")
                        visitInsn(ICONST_1); visitInsn(IADD); visitFieldInsn(PUTFIELD, owner, "calls", "I")
                        Type.getArgumentTypes(desc).forEachIndexed { index, type ->
                            val target = when (type.sort) { Type.BOOLEAN -> "lastBoolean"; Type.FLOAT -> "lastFloat"; Type.OBJECT -> "lastReason"; else -> null }
                            if (target != null && fields.any { it.first == target && it.second == type.descriptor }) {
                                visitVarInsn(ALOAD, 0); visitVarInsn(type.getOpcode(ILOAD), index + 1)
                                visitFieldInsn(PUTFIELD, owner, target, type.descriptor)
                            }
                        }
                        visitInsn(RETURN)
                    }
                    visitMaxs(0, 0); visitEnd()
                }
            }
            w.visitEnd(); val bytes = w.toByteArray(); return defineClass(name, bytes, 0, bytes.size)
        }
    }
    private fun put(instance: Any, field: String, value: Any?) = instance.javaClass.getField(field).set(instance, value)
    private fun FixtureLoader.instance(name: String, vararg fields: Pair<String, Any?>): Any = loadClass(base + name).getConstructor().newInstance().also { value -> fields.forEach { put(value, it.first, it.second) } }
    private data class World(val loader: FixtureLoader, val values: MutableMap<String, Any>, val app: Any)
    private fun world(scene: Boolean = false, collapse: String = "(ZF)V"): World {
        val loader = FixtureLoader(javaClass.classLoader!!)
        val dependency = loader.define(base + "Dependency", listOf("sDependency" to "Lcom/android/systemui/Dependency;", "mDependencies" to "Ljava/util/Map;"))
        loader.define(base + "SystemUIApplication", listOf("mComponents" to "Ljava/util/Map;", "mServices" to "[Ljava/lang/Object;"))
        loader.define(base + "statusbar.phone.StatusBar", listOf("mNotificationPanel" to "Lcom/android/systemui/statusbar/phone/NotificationPanelView;"))
        loader.define(base + "statusbar.phone.NotificationPanelView", listOf("mExpandedFraction" to "F", "mBarState" to "I", "mDozing" to "Z",
            "mQsExpansionHeight" to "F", "mQsMinExpansionHeight" to "I", "mQsMaxExpansionHeight" to "I", "mSplitShadeEnabled" to "Z", "calls" to "I",
            "lastBoolean" to "Z", "lastFloat" to "F", "lastReason" to "Ljava/lang/String;"),
            mapOf("expandToNotifications()V" to "", "expandToQs()V" to "", "closeQs()V" to "", "collapse$collapse" to ""))
        if (scene) {
            loader.define("com.android.compose.animation.scene.TransitionKey", emptyList())
            loader.define(base + "shade.domain.interactor.ShadeModeInteractor", listOf("dual" to "Z", "split" to "Z"),
                mapOf("isDualShade()Z" to "dual", "isSplitShade()Z" to "split"))
            loader.define(base + "shade.domain.interactor.ShadeInteractorSceneContainerImpl", listOf(
                "shadeModeInteractor" to "Lcom/android/systemui/shade/domain/interactor/ShadeModeInteractor;", "shade" to "Lkotlinx/coroutines/flow/StateFlow;", "qs" to "Lkotlinx/coroutines/flow/StateFlow;", "calls" to "I"),
                mapOf("getShadeExpansionFlow()Lkotlinx/coroutines/flow/StateFlow;" to "shade", "getQsExpansionFlow()Lkotlinx/coroutines/flow/StateFlow;" to "qs",
                    "expandNotificationsShade(Ljava/lang/String;Lcom/android/compose/animation/scene/TransitionKey;)V" to "",
                    "collapseNotificationsShade(Ljava/lang/String;Lcom/android/compose/animation/scene/TransitionKey;)V" to "",
                    "collapseEitherShade(Ljava/lang/String;Lcom/android/compose/animation/scene/TransitionKey;)V" to "",
                    "expandQuickSettingsShade(Ljava/lang/String;Lcom/android/compose/animation/scene/TransitionKey;)V" to "",
                    "collapseQuickSettingsShade(Ljava/lang/String;Lcom/android/compose/animation/scene/TransitionKey;Z)V" to ""))
            loader.define(base + "shade.domain.interactor.ShadeInteractorImpl", listOf("baseShadeInteractor" to "Ljava/lang/Object;"))
            loader.define(base + "shade.ShadeSurfaceImpl", listOf("shadeInteractor" to "Ljava/lang/Object;"))
            loader.define(base + "statusbar.phone.CentralSurfacesImpl", listOf("mShadeSurface" to "Ljava/lang/Object;"))
        }
        val values = linkedMapOf<String, Any>()
        val dep = loader.instance("Dependency", "mDependencies" to values)
        dependency.getField("sDependency").set(null, dep)
        return World(loader, values, loader.instance("SystemUIApplication", "mComponents" to linkedMapOf<String, Any>()))
    }
    private fun World.bind() = NotificationPanelBindings(SystemBarMembers(loader), { app }, null)
    private fun World.panel(): Any = loader.instance("statusbar.phone.NotificationPanelView", "mExpandedFraction" to 0.3f,
        "mQsExpansionHeight" to 10f, "mQsMinExpansionHeight" to 10, "mQsMaxExpansionHeight" to 100)

    @Test fun android10ComponentRegistryFindsLivePanelAndCompactRowIsClosed() {
        val w = world(); val panel = w.panel()
        put(w.app, "mComponents", mapOf("StatusBar" to w.loader.instance("statusbar.phone.StatusBar", "mNotificationPanel" to panel)))
        val b = w.bind(); val t = b.discover(); assertSame(panel, t.panel)
        val state = b.read(t, 0, 1, 1); assertEquals(true, state.notificationOpen); assertEquals(false, state.quickSettingsOpen)
        b.control(t, NotificationPanels.QS_CLOSE, state); assertEquals(1, panel.javaClass.getField("calls").getInt(panel))
    }
    @Test fun android17ActiveSurfaceReachesSceneButAnUnusedSceneClassDoesNotWin() {
        val w = world(scene = true); val panel = w.panel(); w.values["legacy"] = panel
        val b = w.bind(); assertSame(panel, b.discover().panel)
        val scene = w.loader.instance("shade.domain.interactor.ShadeInteractorSceneContainerImpl", "shadeModeInteractor" to w.loader.instance("shade.domain.interactor.ShadeModeInteractor"),
            "shade" to MutableStateFlow(0.2f), "qs" to MutableStateFlow(0.8f))
        val interactor = w.loader.instance("shade.domain.interactor.ShadeInteractorImpl", "baseShadeInteractor" to scene)
        val surface = w.loader.instance("shade.ShadeSurfaceImpl", "shadeInteractor" to interactor)
        w.values["central"] = w.loader.instance("statusbar.phone.CentralSurfacesImpl", "mShadeSurface" to surface)
        val targets = b.discover(); assertSame(scene, targets.scene); assertNull(targets.panel)
        val state = b.read(targets, 0, 1, 1); assertEquals(true, state.notificationOpen); assertEquals(true, state.quickSettingsOpen)
        b.control(targets, NotificationPanels.QS_CLOSE, state); assertEquals(1, scene.javaClass.getField("calls").getInt(scene))
    }
    @Test fun fixedSplitCannotCloseQsByMutatingTheWholeShadeAndRebuiltPanelIsReadFresh() {
        val w = world(); val first = w.panel(); put(first, "mSplitShadeEnabled", true); w.values["panel"] = first
        val b = w.bind(); val t = b.discover(); val state = b.read(t, 0, 1, 1)
        assertThrows(CapabilityUnavailable::class.java) { b.control(t, NotificationPanels.QS_CLOSE, state) }
        assertEquals(0, first.javaClass.getField("calls").getInt(first))
        val next = w.panel(); put(next, "mExpandedFraction", 0f); w.values["panel"] = next
        assertSame(next, b.discover().panel); assertEquals(false, b.read(b.discover(), 0, 1, 2).notificationOpen)
    }
    @Test fun ambiguousControllersAreRejectedInsteadOfPickingTheFirst() {
        val w = world(); w.values["one"] = w.panel(); w.values["two"] = w.panel()
        assertThrows(IllegalStateException::class.java) { w.bind().discover() }
    }
    @Test fun nativeCollapseSignaturesKeepDelayAndSpeedArguments() {
        for (signature in listOf("(ZF)V", "(FZ)V", "(ZFLjava/lang/String;)V")) {
            val w = world(collapse = signature); val panel = w.panel(); w.values["panel"] = panel
            put(panel, "lastBoolean", true)
            val b = w.bind(); val targets = b.discover()
            b.control(targets, NotificationPanels.SHADE_CLOSE, b.read(targets, 0, 1, 1))
            assertEquals(1, panel.javaClass.getField("calls").getInt(panel))
            assertFalse(panel.javaClass.getField("lastBoolean").getBoolean(panel))
            assertEquals(1f, panel.javaClass.getField("lastFloat").getFloat(panel), 0f)
            if (signature.contains("String")) assertEquals("Hukori", panel.javaClass.getField("lastReason").get(panel))
        }
    }
    @Test fun hyper4UsesMigratedCenterAndLiveHeightWithoutClosingNotificationShade() {
        val w = world(); val l = w.loader
        val contentType = "com.miui.systemui.controlcenter.container.ControlCenterContentController"
        val expandType = "com.miui.systemui.controlcenter.container.ControlCenterExpandControllerDelegate"
        val centerType = "com.miui.systemui.controlcenter.ControlCenterImpl"
        l.define(contentType, listOf("content" to "Ljava/lang/Object;"))
        l.define(expandType, listOf("expandController" to "Ljava/lang/Object;", "height" to "F"), mapOf("getExpandHeight()F" to "height"))
        l.define(centerType, listOf("content" to "L${contentType.replace('.', '/')};", "delegate" to "L${expandType.replace('.', '/')};",
            "enabled" to "Z", "calls" to "I", "lastBoolean" to "Z"), mapOf("expand(Z)V" to "", "collapse(Z)V" to "",
            "getPanelEnabled()Z" to "enabled", "getContentController()L${contentType.replace('.', '/')};" to "content",
            "getExpandControllerDelegate()L${expandType.replace('.', '/')};" to "delegate"))
        val controllerType = base + "controlcenter.policy.ControlCenterControllerImpl"
        l.define(controllerType, listOf("controlCenter" to "L${centerType.replace('.', '/')};", "enabled" to "Z"), mapOf("isUseControlCenter()Z" to "enabled"))
        fun obj(type: String) = l.loadClass(type).getConstructor().newInstance()
        val content = obj(contentType).also { put(it, "content", Any()) }
        val delegate = obj(expandType).also { put(it, "expandController", Any()); put(it, "height", 0.1f) }
        val center = obj(centerType).also { put(it, "content", content); put(it, "delegate", delegate); put(it, "enabled", true) }
        w.values["center"] = obj(controllerType).also { put(it, "controlCenter", center); put(it, "enabled", true) }
        val panel = w.panel(); w.values["panel"] = panel
        val b = w.bind(); val targets = b.discover(); val state = b.read(targets, 0, 1, 1)
        assertEquals("INDEPENDENT", state.layout); assertEquals(true, state.quickSettingsOpen)
        b.control(targets, NotificationPanels.QS_CLOSE, state)
        assertEquals(1, center.javaClass.getField("calls").getInt(center)); assertEquals(0, panel.javaClass.getField("calls").getInt(panel))
        assertTrue(center.javaClass.getField("lastBoolean").getBoolean(center))
        put(delegate, "height", 0f); assertEquals(false, b.read(targets, 0, 1, 2).quickSettingsOpen)
        b.control(targets, NotificationPanels.QS_OPEN, state)
        put(center, "enabled", false)
        assertThrows(CapabilityUnavailable::class.java) { b.control(targets, NotificationPanels.QS_OPEN, state) }
        assertEquals(2, center.javaClass.getField("calls").getInt(center))
        put(delegate, "expandController", null); assertNull(b.read(targets, 0, 1, 3).quickSettingsOpen)
        put(content, "content", null)
        assertThrows(CapabilityUnavailable::class.java) { b.control(targets, NotificationPanels.QS_CLOSE, state) }
        assertEquals(2, center.javaClass.getField("calls").getInt(center))
    }

}
