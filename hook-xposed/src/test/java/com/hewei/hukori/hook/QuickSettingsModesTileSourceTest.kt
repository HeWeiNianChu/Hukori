package com.hewei.hukori.hook

import com.hewei.hukori.runtime.CapabilityUnavailable
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import org.objectweb.asm.Opcodes.*
import java.time.Instant
import java.util.ArrayDeque
import java.util.concurrent.ExecutionException
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext

class QuickSettingsModesTileSourceTest {
    private fun assertPreservedFailure(original: Throwable, actual: Throwable) {
        assertEquals(original.javaClass, actual.javaClass)
        assertEquals(original.message, actual.message)
        if (actual !== original) {
            // kotlinx.coroutines 1.11.0 may recover a suspend boundary by copying the exception.
            // Require its original cause by identity and the recovery marker, not message alone.
            assertSame(original, actual.cause)
            assertTrue(actual.stackTrace.any { it.className.startsWith("_COROUTINE.") })
        }
    }
    private class Queue : CoroutineDispatcher() {
        val pending = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { pending.add(block) }
        fun drain() {
            var remaining = 10000
            while (pending.isNotEmpty()) { check(remaining-- > 0); pending.removeFirst().run() }
        }
    }
    private class World(optimized: Boolean = true, older: Boolean = false, narrowedFlow: Boolean = false) : AutoCloseable {
        val w = QuickSettingsZenFixture(optimized)
        val queue = Queue()
        var leases = 0
        val calls: QuickSettingsForeignCalls
        val recent = MutableStateFlow<Any>(listOf("recently-off", "second"))
        var receivedModes: List<Any>? = null
        var receivedIds: List<String>? = null
        var model: suspend (List<Any>, List<String>) -> Any? = { modes, ids -> modes to ids }
        val activeName = "com.android.systemui.statusbar.policy.domain.model.ActiveZenModes"
        val tileName = "com.android.systemui.qs.tiles.impl.modes.domain.model.ModesTileModel"
        var activeModel: suspend (List<Any>) -> Any? = { modes -> w.instance(activeName).also { w.put(it, "payload", modes) } }
        var tileModel: (Any) -> Any? = { active -> w.instance(tileName).also { w.put(it, "payload", active) } }
        var tileBuilds = 0
        val source: Any
        val reader: QuickSettingsModesTileSource
        private fun desc(name: String) = "L${name.replace('.', '/')};"
        init {
            if (narrowedFlow) defineNarrowedFlowHelpers()
            calls = QuickSettingsForeignCalls(SystemBarMembers(w.loader), { leases++; AutoCloseable { leases-- } })
            val name = "com.android.systemui.qs.tiles.impl.modes.domain.interactor.ModesTileDataInteractor"
            val interactorName = "com.android.systemui.statusbar.policy.domain.interactor.ZenModeInteractor"
            if (older) {
                w.loader.define(name, mapOf("zenModeInteractor" to desc(interactorName), "build" to "Lkotlin/jvm/functions/Function1;"),
                    methods = mapOf("buildTileData(${desc(activeName)})${desc(tileName)}" to { owner ->
                        visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "build", "Lkotlin/jvm/functions/Function1;"); visitVarInsn(ALOAD, 1)
                        visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                        visitTypeInsn(CHECKCAST, tileName.replace('.', '/')); visitInsn(ARETURN)
                    }))
                source = w.instance(name)
                val zen = requireNotNull(w.get(w.source, "zenModeInteractor")); w.put(source, "zenModeInteractor", zen)
                w.put(zen, "activeBuilder", { modes: List<Any>, continuation: Continuation<Any?> ->
                    receivedModes = modes
                    @Suppress("UNCHECKED_CAST")
                    (activeModel as Function2<List<Any>, Continuation<Any?>, Any?>).invoke(modes, continuation)
                })
                w.put(source, "build", { active: Any -> tileBuilds++; tileModel(active) })
            } else {
                w.loader.define(name, mapOf("zenModeInteractor" to desc(interactorName), "recentlyDeactivatedModeIds" to "Lkotlinx/coroutines/flow/StateFlow;",
                    "build" to "Lkotlin/jvm/functions/Function3;"))
                source = w.instance(name)
                w.put(source, "zenModeInteractor", w.get(w.source, "zenModeInteractor")); w.put(source, "recentlyDeactivatedModeIds", recent)
                w.put(source, "build", { modes: List<Any>, ids: List<String>, continuation: Continuation<Any?> ->
                    receivedModes = modes; receivedIds = ids
                    @Suppress("UNCHECKED_CAST")
                    (model as Function3<List<Any>, List<String>, Continuation<Any?>, Any?>).invoke(modes, ids, continuation)
                })
                w.loader.define("$name\$tileData\$1", mapOf("owner" to desc(name)), methods = mapOf(
                    "<init>(${desc(name)}Lkotlin/coroutines/Continuation;)V" to { owner ->
                        visitVarInsn(ALOAD, 0); visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false)
                        visitVarInsn(ALOAD, 0); visitVarInsn(ALOAD, 1); visitFieldInsn(PUTFIELD, owner, "owner", desc(name)); visitInsn(RETURN)
                    }, "invoke(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;" to { owner ->
                        visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "owner", desc(name))
                        visitFieldInsn(GETFIELD, name.replace('.', '/'), "build", "Lkotlin/jvm/functions/Function3;")
                        visitVarInsn(ALOAD, 1); visitVarInsn(ALOAD, 2); visitVarInsn(ALOAD, 3)
                        visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function3", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                        visitInsn(ARETURN)
                    }), interfaces = listOf("kotlin/jvm/functions/Function3"))
            }
            reader = QuickSettingsModesTileSource(SystemBarMembers(w.loader), w.loader.loadClass(name))
        }
        private fun defineNarrowedFlowHelpers() {
            val originalResults = Class.forName("kotlin.ResultKt")
            val create = originalResults.getDeclaredMethod("createFailure", Throwable::class.java)
            val check = originalResults.getDeclaredMethod("throwOnFailure", Any::class.java)
            val results = w.loader.define("kotlin.ResultKt", mapOf("create" to "Lkotlin/jvm/functions/Function1;", "check" to "Lkotlin/jvm/functions/Function1;"),
                methods = mapOf("createFailure(Ljava/lang/Throwable;)Lkotlin/Result\$Failure;" to { owner ->
                    visitFieldInsn(GETSTATIC, owner, "create", "Lkotlin/jvm/functions/Function1;"); visitVarInsn(ALOAD, 0)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, "kotlin/Result\$Failure"); visitInsn(ARETURN)
                }, "throwOnFailure(Ljava/lang/Object;)V" to { owner ->
                    visitFieldInsn(GETSTATIC, owner, "check", "Lkotlin/jvm/functions/Function1;"); visitVarInsn(ALOAD, 0)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitInsn(POP); visitInsn(RETURN)
                }), staticFields = setOf("create", "check"), staticMethods = setOf("createFailure", "throwOnFailure"))
            results.getField("create").set(null, { error: Throwable -> create.invoke(null, error) })
            results.getField("check").set(null, { value: Any? ->
                try { check.invoke(null, value) } catch (error: java.lang.reflect.InvocationTargetException) { throw error.targetException }
            })
            val flow = "kotlinx.coroutines.flow.Flow"
            val collector = "kotlinx.coroutines.flow.FlowCollector"
            val continuation = "kotlin.coroutines.Continuation"
            val one = "kotlinx.coroutines.flow.FlowKt__BuildersKt\$flowOf\$\$inlined\$unsafeFlow\$2"
            val merged = "kotlinx.coroutines.flow.FlowKt__ZipKt\$combine\$\$inlined\$unsafeFlow\$1"
            for (type in listOf(one, merged)) w.loader.define(type, mapOf("delegate" to desc(flow)), methods = mapOf(
                "collect(${desc(collector)}${desc(continuation)})Ljava/lang/Object;" to { owner ->
                    visitVarInsn(ALOAD, 0); visitFieldInsn(GETFIELD, owner, "delegate", desc(flow)); visitVarInsn(ALOAD, 1); visitVarInsn(ALOAD, 2)
                    visitMethodInsn(INVOKEINTERFACE, flow.replace('.', '/'), "collect", "(${desc(collector)}${desc(continuation)})Ljava/lang/Object;", true)
                    visitInsn(ARETURN)
                }), interfaces = listOf(flow.replace('.', '/')))
            val helpers = w.loader.define("kotlinx.coroutines.flow.FlowKt", mapOf("one" to "Lkotlin/jvm/functions/Function1;",
                "merged" to "Lkotlin/jvm/functions/Function3;", "first" to "Lkotlin/jvm/functions/Function2;"), methods = mapOf(
                "flowOf(Ljava/lang/Object;)${desc(one)}" to { owner ->
                    visitFieldInsn(GETSTATIC, owner, "one", "Lkotlin/jvm/functions/Function1;"); visitVarInsn(ALOAD, 0)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function1", "invoke", "(Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, one.replace('.', '/')); visitInsn(ARETURN)
                }, "flowCombine(${desc(flow)}${desc(flow)}Lkotlin/jvm/functions/Function3;)${desc(merged)}" to { owner ->
                    visitFieldInsn(GETSTATIC, owner, "merged", "Lkotlin/jvm/functions/Function3;")
                    visitVarInsn(ALOAD, 0); visitVarInsn(ALOAD, 1); visitVarInsn(ALOAD, 2)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function3", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true)
                    visitTypeInsn(CHECKCAST, merged.replace('.', '/')); visitInsn(ARETURN)
                }, "first(${desc(continuation)}${desc(flow)})Ljava/lang/Object;" to { owner ->
                    visitFieldInsn(GETSTATIC, owner, "first", "Lkotlin/jvm/functions/Function2;"); visitVarInsn(ALOAD, 1); visitVarInsn(ALOAD, 0)
                    visitMethodInsn(INVOKEINTERFACE, "kotlin/jvm/functions/Function2", "invoke", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", true); visitInsn(ARETURN)
                }), staticFields = setOf("one", "merged", "first"), staticMethods = setOf("flowOf", "flowCombine", "first"))
            helpers.getField("one").set(null, { value: Any? -> w.instance(one).also { w.put(it, "delegate", flowOf(value)) } })
            helpers.getField("merged").set(null, { left: Flow<Any?>, right: Flow<Any?>, original: Any ->
                @Suppress("UNCHECKED_CAST")
                val transform = original as suspend (Any?, Any?) -> Any?
                w.instance(merged).also { w.put(it, "delegate", combine(left, right, transform)) }
            })
            helpers.getField("first").set(null, { value: Flow<Any?>, completion: Continuation<Any?> ->
                val action: suspend (Flow<Any?>) -> Any? = { it.first() }
                @Suppress("UNCHECKED_CAST")
                (action as Function2<Flow<Any?>, Continuation<Any?>, Any?>).invoke(value, completion)
            })
        }
        fun add(id: String, enabled: Boolean = true, active: Boolean = false, origin: Int = 0): Any =
            w.instance("android.service.notification.ZenModeConfig\$ZenRule").also {
                for ((field, value) in mapOf("id" to id, "name" to "mode $id", "pkg" to "app.$id", "iconResName" to "app:drawable/mode",
                    "enabled" to enabled, "active" to active, "disabledOrigin" to origin, "allowManualInvocation" to true,
                    "creationTime" to 7654L, "type" to 3, "zenMode" to 4, "triggerDescription" to "when at home",
                    "lastManualActivation" to Instant.ofEpochSecond(4321), "conditionId" to w.instance("android.net.Uri"),
                    "zenPolicy" to w.instance("android.service.notification.ZenPolicy"), "zenDeviceEffects" to w.instance("android.service.notification.ZenDeviceEffects"),
                    "component" to w.instance("android.content.ComponentName"), "configurationActivity" to w.instance("android.content.ComponentName"))) w.put(it, field, value)
                w.automaticRules[id] = it
            }
        fun start() = calls.first(queue) { reader.flow(source, w.user) }
        fun read(): Any? {
            val call = start(); queue.drain()
            return try { call.result.get(5, java.util.concurrent.TimeUnit.SECONDS) } catch (error: ExecutionException) { throw requireNotNull(error.cause) }
        }
        fun clean() { assertTrue(calls.idle); assertEquals(0, leases); assertTrue(queue.pending.isEmpty()) }
        override fun close() { calls.close(); queue.drain(); clean() }
    }

    @Test fun oneSnapshotPreservesAllAutomaticFieldsStatusesAndRecentModeIds() {
        World().use { x ->
            val w = x.w
            val cases = listOf(Triple("active", true, "ENABLED_AND_ACTIVE"), Triple("off", true, "ENABLED"),
                Triple("user-disabled", false, "DISABLED_BY_USER"), Triple("implicit:other-disabled", false, "DISABLED_BY_OTHER"))
            val originals = cases.associate { (id, enabled, status) -> id to x.add(id, enabled, status == "ENABLED_AND_ACTIVE", if (id == "user-disabled") 3 else 0) }
            x.read()
            assertEquals(1, w.reads); assertEquals(listOf("recently-off", "second"), x.receivedIds)
            val modes = requireNotNull(x.receivedModes); assertEquals(5, modes.size)
            assertEquals(listOf("MANUAL_RULE", "active", "implicit:other-disabled", "off", "user-disabled"), modes.map { w.get(it, "id") })
            for ((id, _, status) in cases) {
                val mode = modes.single { w.get(it, "id") == id }; val raw = originals.getValue(id)
                val rule = requireNotNull(w.get(mode, "rule"))
                val kind = if (id.startsWith("implicit:")) "IMPLICIT" else "NORMAL"
                assertSame(w.loader.loadClass("com.android.settingslib.notification.modes.ZenMode\$Kind").getField(kind).get(null), w.get(mode, "kind"))
                assertSame(w.loader.loadClass("com.android.settingslib.notification.modes.ZenMode\$Status").getField(status).get(null), w.get(mode, "status"))
                assertEquals(Instant.ofEpochSecond(4321), w.get(mode, "last"))
                for ((out, input) in mapOf("name" to "name", "conditionId" to "conditionId", "pkg" to "pkg", "type" to "type", "policy" to "zenPolicy",
                    "effects" to "zenDeviceEffects", "manual" to "allowManualInvocation", "activity" to "configurationActivity", "creation" to "creationTime",
                    "enabled" to "enabled", "owner" to "component", "trigger" to "triggerDescription")) assertEquals(out, w.get(raw, input), w.get(rule, out))
                assertEquals(14, w.get(rule, "filter")); assertEquals(42, w.get(rule, "icon"))
            }
            x.clean()
        }
    }

    @Test fun ordinaryConstructorReceivesOriginalRuleAndFreshReadsDoNotReuseOldModeLists() {
        World(false).use { x ->
            val raw = x.add("one"); x.read()
            val mode = requireNotNull(x.receivedModes).single { x.w.get(it, "id") == "one" }
            assertSame(raw, x.w.get(mode, "raw")); x.w.automaticRules.clear(); x.recent.value = emptyList<String>()
            x.read(); assertEquals(2, x.w.reads); assertEquals(1, requireNotNull(x.receivedModes).size); assertEquals(emptyList<String>(), x.receivedIds)
        }
    }

    @Test fun wrongUsersMalformedIdsAndOverBudgetConfigNeverReachOriginalModel() {
        World().use { x ->
            x.w.put(x.w.snapshot, "user", 0); assertThrows(CapabilityUnavailable::class.java) { x.read() }; assertNull(x.receivedModes)
            x.w.put(x.w.snapshot, "user", 10); val raw = x.add("one"); x.w.put(raw, "id", "other")
            assertThrows(CapabilityUnavailable::class.java) { x.read() }; assertNull(x.receivedModes)
            x.w.put(raw, "id", "one"); x.recent.value = listOf(123)
            assertThrows(CapabilityUnavailable::class.java) { x.read() }; assertNull(x.receivedModes)
            x.recent.value = emptyList<String>()
            for (i in 1..4096) x.w.automaticRules["$i"] = raw
            assertThrows(CapabilityUnavailable::class.java) { x.read() }; assertNull(x.receivedModes)
            x.w.automaticRules.clear(); x.read(); assertEquals(1, requireNotNull(x.receivedModes).size)
        }
    }

    @Test fun resourceFallbackIsRestrictedToMissingPackagesAndUserContextIsChecked() {
        World().use { x ->
            x.add("one")
            val absent = x.w.instance("android.content.pm.PackageManager\$NameNotFoundException") as Throwable
            x.w.resourceRead = { throw absent }; x.read()
            val mode = requireNotNull(x.receivedModes).single { x.w.get(it, "id") == "one" }
            assertEquals(0, x.w.get(requireNotNull(x.w.get(mode, "rule")), "icon"))
            val original = SecurityException("denied")
            x.w.resourceRead = { throw original }; assertSame(original, assertThrows(SecurityException::class.java) { x.read() })
            x.w.resourceRead = { x.w.resources }; x.w.put(x.w.userContext, "id", 11)
            assertThrows(CapabilityUnavailable::class.java) { x.read() }
            x.w.put(x.w.userContext, "id", 10); x.read(); x.clean()
        }
    }

    @Test fun originalSuspendingModelKeepsOwnershipUntilItsChildrenActuallyExit() {
        World().use { x ->
            val release = CompletableDeferred<Unit>(); val entered = CompletableDeferred<Unit>()
            x.model = { _, _ -> coroutineScope {
                launch { withContext(NonCancellable) { entered.complete(Unit); release.await() } }
                "mapped"
            } }
            val call = x.start()
            try {
                x.queue.drain()
                assertTrue(entered.isCompleted); assertFalse(call.result.isDone); assertEquals(1, x.leases)
                call.cancel(); x.queue.drain(); assertFalse(call.result.isDone); assertFalse(x.calls.idle); assertEquals(1, x.leases)
                release.complete(Unit); x.queue.drain(); assertTrue(call.result.isCompletedExceptionally); x.clean()
            } finally { release.complete(Unit); call.cancel(); x.queue.drain() }
        }
    }

    @Test fun originalModelFailureIsPropagatedAndCancelledQueuedReadsDoNotQuery() {
        World().use { x ->
            val failure = IllegalArgumentException("original model failed")
            x.model = { _, _ -> throw failure }
            assertPreservedFailure(failure, assertThrows(IllegalArgumentException::class.java) { x.read() }); x.clean()
            val before = x.w.reads; val call = x.start(); call.cancel(); x.queue.drain()
            assertEquals(before, x.w.reads); assertTrue(call.result.isCompletedExceptionally); x.clean()
        }
    }

    @Test fun olderActiveModesLayoutUsesBothOriginalBuildersWithoutRecentModeOrRepositoryReplay() {
        World(optimized = false, older = true).use { x ->
            val active = x.w.instance(x.activeName)
            x.activeModel = { modes -> assertEquals(2, modes.size); active }
            x.add("ordinary")
            val result = requireNotNull(x.read())
            assertSame(active, x.w.get(result, "payload")); assertEquals(1, x.tileBuilds)
            assertEquals(1, x.w.reads); assertNull(x.receivedIds); x.clean()
        }
    }

    @Test fun olderActiveModesSuspensionMapsExactlyOnceAndPropagatesOriginalFailures() {
        World(older = true, narrowedFlow = true).use { x ->
            val active = x.w.instance(x.activeName); val release = CompletableDeferred<Unit>()
            x.activeModel = { release.await(); active }
            val call = x.start()
            try {
                x.queue.drain(); assertFalse(call.result.isDone); assertEquals(0, x.tileBuilds)
                release.complete(Unit); x.queue.drain()
                assertSame(active, x.w.get(requireNotNull(call.result.get(5, java.util.concurrent.TimeUnit.SECONDS)), "payload"))
                assertEquals(1, x.tileBuilds); x.clean()
            } finally { release.complete(Unit); call.cancel(); x.queue.drain() }
            val failure = IllegalStateException("old icon failed"); val failNow = CompletableDeferred<Unit>()
            x.activeModel = { failNow.await(); throw failure }
            val failed = x.start()
            try {
                x.queue.drain(); failNow.complete(Unit); x.queue.drain()
                assertPreservedFailure(failure, requireNotNull(assertThrows(ExecutionException::class.java) { failed.result.get(5, java.util.concurrent.TimeUnit.SECONDS) }.cause))
                assertEquals(1, x.tileBuilds); x.clean()
            } finally { failNow.complete(Unit); failed.cancel(); x.queue.drain() }
            val mappingFailure = IllegalArgumentException("old tile builder failed")
            x.activeModel = { active }; x.tileModel = { throw mappingFailure }
            assertPreservedFailure(mappingFailure, assertThrows(IllegalArgumentException::class.java) { x.read() }); x.clean()
        }
    }

    @Test fun olderActiveModeCancellationKeepsChildOwnershipAndSkipsTileMapping() {
        World(older = true).use { x ->
            val release = CompletableDeferred<Unit>(); val entered = CompletableDeferred<Unit>()
            x.activeModel = { coroutineScope {
                launch { withContext(NonCancellable) { entered.complete(Unit); release.await() } }
                x.w.instance(x.activeName)
            } }
            val call = x.start()
            try {
                x.queue.drain(); assertTrue(entered.isCompleted)
                call.cancel(); x.queue.drain(); assertFalse(call.result.isDone); assertEquals(1, x.leases)
                assertEquals(0, x.tileBuilds)
                release.complete(Unit); x.queue.drain(); assertTrue(call.result.isCompletedExceptionally)
                assertEquals(0, x.tileBuilds); x.clean()
            } finally { release.complete(Unit); call.cancel(); x.queue.drain() }
        }
    }

    @Test fun optimizedFlowHelpersKeepNarrowedReturnTypesAndOriginalSuspendBehavior() {
        for (older in listOf(false, true)) World(older = older, narrowedFlow = true).use { x ->
            x.add("sample")
            assertNotNull(x.read()); assertEquals(1, x.w.reads)
            assertEquals(2, requireNotNull(x.receivedModes).size); x.clean()
        }
    }
}
