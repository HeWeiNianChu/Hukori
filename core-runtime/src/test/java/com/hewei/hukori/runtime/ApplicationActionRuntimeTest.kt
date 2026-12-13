package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class ApplicationActionRuntimeTest {
    private fun tasks(vararg ids: Int) = ids.map { ApplicationTask(it, "app.p$it", 0, 0) }
    @Test fun traversalKeepsOriginalOrderDespiteRecentsReorderingAndWrapsBothDirections() {
        var now = 0L; val sessions = ApplicationSwitchSessions({ now })
        val first = sessions.choose(0, 0, 1, tasks(1, 2, 3), true)
        assertEquals(2, first.target?.id); sessions.submitted(first)
        val second = sessions.choose(0, 0, 2, tasks(2, 1, 3), true)
        assertEquals(3, second.target?.id); sessions.submitted(second)
        val wrap = sessions.choose(0, 0, 3, tasks(3, 2, 1), true)
        assertEquals(1, wrap.target?.id); sessions.submitted(wrap)
        assertEquals(3, sessions.choose(0, 0, 1, tasks(1, 3, 2), false).target?.id)
        now = 5001
        assertEquals(3, sessions.choose(0, 0, 1, tasks(1, 3, 2), true).target?.id)
    }
    @Test fun departureRemovedTasksUserDisplayAndDuplicateAppsCannotCorruptSession() {
        val sessions = ApplicationSwitchSessions({ 1L })
        sessions.submitted(sessions.choose(0, 0, 1, tasks(1, 2, 3, 4), true))
        assertEquals(4, sessions.choose(0, 0, 2, tasks(2, 1, 4), true).target?.id)
        assertEquals(1, sessions.choose(0, 0, 4, tasks(4, 1, 2), true).target?.id)
        assertNull(sessions.choose(1, 0, 1, tasks(1, 2), true).target)
        assertNull(sessions.choose(0, 1, 1, tasks(1, 2), true).target)
        assertNull(sessions.choose(0, 0, 1, listOf(ApplicationTask(1, "same", 0, 0), ApplicationTask(2, "same", 0, 0)), true).target)
    }
    @Test fun appDeduplicationRetainsCurrentTaskIdentity() {
        val sessions = ApplicationSwitchSessions({ 1L })
        val recent = listOf(ApplicationTask(1, "app.same", 0, 0), ApplicationTask(2, "app.other", 0, 0), ApplicationTask(3, "app.same", 0, 0))
        assertEquals(2, sessions.choose(0, 0, 3, recent, true).target?.id)
    }
    @Test fun lateSwitchCompletionCannotRepopulateResetSession() {
        val sessions = ApplicationSwitchSessions({ 1L })
        val pending = sessions.choose(0, 0, 1, tasks(1, 2, 3), true)
        sessions.clear(); sessions.submitted(pending)
        assertEquals(3, sessions.choose(0, 0, 2, tasks(2, 3, 1), true).target?.id)
    }
    @Test fun actualEngineRetainsPartialResultsInFailureDetailAndContinuedBindings() {
        val done = CompletableFuture<ExecutionRecord>()
        val items = listOf(mapOf("packageName" to "a.b", "status" to "COMPLETED"), mapOf("packageName" to "c.d", "status" to "UNKNOWN"))
        RuleEngine("app-action-partial", changed = { if(it.status != RunStatus.RUNNING) done.complete(it) },
            configureHandlers = { handlers ->
                handlers.register("test.partial", ActionHandler { _, _, _ -> ApplicationActionResults.finish(10, items) }, ConditionHandler { false })
                handlers.register("test.retained", ActionHandler { _, bindings, _ ->
                    val retained = bindings["result"] as Map<*, *>
                    assertEquals(items, retained["items"]); "retained"
                }, ConditionHandler { false })
            }).use { engine ->
            val rule = RuleDefinition(hook = null, actions = listOf(
                ScriptNode(provider = "test.partial", continueOnError = true), ScriptNode(provider = "test.retained")))
            val id = engine.run(rule)
            val result = done.get(10, TimeUnit.SECONDS)
            assertEquals(RunStatus.FAILED, result.status)
            assertEquals(2, result.steps.size)
            assertEquals(RunStatus.SUCCESS, result.steps.last().status)
            val output = engine.executionOutput(id, 0).toString()
            assertTrue(output, output.contains("a.b") && output.contains("UNKNOWN"))
        }
    }
    @Test fun cancellingBatchKeepsCompletedTargetAndDoesNotPublishLateResults() {
        val ready = CountDownLatch(1)
        val done = CompletableFuture<ExecutionRecord>()
        val pending = CompletableFuture<Any?>()
        val worker = CompletableFuture<RunToken>()
        val provider = DeviceAppControls.FREEZE
        val first = mapOf("target" to "fixture.first", "status" to "COMPLETED")
        val second = mapOf("target" to "fixture.first")
        RuleEngine("batch-receipt", changed = { if (it.status != RunStatus.RUNNING) done.complete(it) },
            configureHandlers = { handlers -> handlers.register(provider, ActionHandler { _, _, token ->
                token.applicationBatchCompleted(0, first)
                token.applicationBatchSubmitting(10, second)
                worker.complete(token)
                ready.countDown()
                PendingAction(pending) { pending.cancel(false) }
            }, ConditionHandler { false }) }).use { engine ->
            val rule = RuleDefinition(hook = null, actions = listOf(ScriptNode(provider = provider,
                configuration = mapOf("packages" to kotlinx.serialization.json.JsonPrimitive("fixture.first\nfixture.first@${"a".repeat(32)}:42")))))
            val id = engine.run(rule)
            assertTrue("batch did not start", ready.await(10, TimeUnit.SECONDS))
            engine.cancel(id)
            assertEquals(RunStatus.CANCELLED, done.get(10, TimeUnit.SECONDS).status)
            val page = engine.executionOutput(id, 0)
            assertTrue(page.available)
            assertNull("small receipt must fit in one output page", page.nextOffset)
            val result = page.data
            val detail = Wire.json.decodeFromString<ExecutionDetail>(result)
            assertFalse(detail.truncated)
            val output = detail.sections.single {
                it.nodeId == rule.actions.single().id && it.label == "result" && it.kind == "output"
            }
            val receipt = kotlinx.serialization.json.Json.parseToJsonElement(output.text) as kotlinx.serialization.json.JsonObject
            val rows = receipt["items"] as kotlinx.serialization.json.JsonArray
            assertEquals("\"PARTIAL\"", receipt["status"].toString())
            assertEquals("\"COMPLETED\"", (rows[0] as kotlinx.serialization.json.JsonObject)["status"].toString())
            assertEquals(listOf("0", "10"), rows.map { (it as kotlinx.serialization.json.JsonObject)["userId"].toString() })
            assertEquals("\"UNKNOWN\"", (rows[1] as kotlinx.serialization.json.JsonObject)["status"].toString())
            worker.get().applicationBatchCompleted(10, second + ("status" to "COMPLETED"))
            assertEquals(result, engine.executionOutput(id, 0).data)
        }
    }
    @Test fun successfulAppActionDetailContainsActualTargetResults() {
        val done = CompletableFuture<ExecutionRecord>()
        RuleEngine("app-action-success", changed = { if(it.status != RunStatus.RUNNING) done.complete(it) },
            configureHandlers = { handlers -> handlers.register(ApplicationActions.CLEAR_CACHE, ActionHandler { _, _, _ ->
                ApplicationActionResults.finish(0, listOf(mapOf("packageName" to "app.target", "status" to "COMPLETED")))
            }, ConditionHandler { false }) }).use { engine ->
            val id = engine.run(RuleDefinition(hook = null, actions = listOf(ScriptNode(provider = ApplicationActions.CLEAR_CACHE,
                configuration = mapOf("packages" to kotlinx.serialization.json.JsonPrimitive("app.target"))))))
            assertEquals(RunStatus.SUCCESS, done.get(10, TimeUnit.SECONDS).status)
            assertTrue(engine.executionOutput(id, 0).data.contains("app.target"))
        }
    }
    @Test fun applicationOutputFormatterDoesNotCallArbitraryObjectsOrRecurseWithoutBound() {
        val hostile = object { override fun toString(): String = error("must not invoke") }
        assertTrue(ApplicationActionResults.display(mapOf("unsafe" to hostile)).contains("非应用动作数据"))
        val cycle = mutableListOf<Any?>(); cycle.add(cycle)
        assertTrue(ApplicationActionResults.display(cycle).contains("超过展示预算"))
    }
    @Test fun failureRetainsSuccessAndUnknownTargets() {
        val items = listOf(mapOf("packageName" to "a.b", "status" to "COMPLETED"), mapOf("packageName" to "c.d", "status" to "UNKNOWN"))
        val failure = assertThrows(ApplicationActionFailure::class.java) { ApplicationActionResults.finish(10, items) }
        assertEquals(items, failure.output["items"])
        assertEquals(10, failure.output["userId"])
    }
    @Test fun cancelBeforeRegistrationClosesLateRegistrationAndIgnoresLateDelivery() {
        val closed = AtomicInteger(); val delivered = AtomicInteger()
        val action = OneShotAction(RunToken()) { delivered.incrementAndGet() }
        action.cancel(); action.attach(AutoCloseable { closed.incrementAndGet() }); action.deliver()
        assertEquals(1, closed.get()); assertTrue(action.future.isCompletedExceptionally)
    }
    @Test fun cancellingAnInFlightDeliveryWaitsForItsRealExitAndReleasesTheLease() {
        val entered = CountDownLatch(1); val exit = CountDownLatch(1); val released = AtomicInteger()
        val pool = Executors.newSingleThreadExecutor()
        val action = OneShotAction(RunToken()) {
            entered.countDown(); check(exit.await(3, TimeUnit.SECONDS))
            ResumedActionResult("late") { released.incrementAndGet() }
        }
        try {
            val delivery = pool.submit { action.deliver() }
            assertTrue(entered.await(3, TimeUnit.SECONDS)); action.cancel()
            assertFalse(action.future.isDone)
            exit.countDown(); delivery.get(3, TimeUnit.SECONDS)
            assertTrue(action.future.isCompletedExceptionally); assertEquals(1, released.get())
        } finally { exit.countDown(); pool.shutdownNow() }
    }
    @Test fun deadlinePreventsDeliveryAndNoResourcesAccumulateAcrossLongDelayChains() = runBlocking {
        val token = RunToken(); val closed = AtomicInteger()
        repeat(256) {
            val action = OneShotAction(token) { ResumedActionResult("done") { closed.incrementAndGet() } }
            action.attach(AutoCloseable {})
            action.deliver()
            assertEquals("done", PendingAction(action.future, action::cancel).await())
        }
        assertEquals(256, closed.get())
        token.deadlineNanos = 0
        val expired = OneShotAction(token) { error("must not deliver") }; expired.deliver()
        assertTrue(expired.future.isCompletedExceptionally)
    }
    @Test fun storageCallbackWaitCannotBlockSwitchDelayOrCancellationAndRetirementWaitsForExit() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val closed = CountDownLatch(1)
        val controller = SystemControlController(SystemControlBackend { domain, _ -> object : SystemControlBinding {
            override fun execute(plan: SystemControlPlan, token: RunToken): Any {
                if(domain == ControlDomain.APP_STORAGE) { entered.countDown(); release.await(3, TimeUnit.SECONDS) }
                return mapOf("status" to "SUBMITTED")
            }
            override fun read(plan: SystemControlPlan, token: RunToken): Any = error("unused")
            override fun matches(plan: SystemControlPlan, value: Any): Boolean = error("unused")
            override fun close() { if(domain == ControlDomain.APP_STORAGE) closed.countDown() }
        } }, { 0 })
        val storage = controller.prepare(SystemControlPlan(ApplicationActions.CLEAR_DATA, "storage", emptyMap()))
        val switch = controller.prepare(SystemControlPlan(ApplicationActions.NEXT, "switch", emptyMap()))
        val delay = controller.prepare(SystemControlPlan(ApplicationActions.DELAY, "delay", emptyMap()))
        val token = RunToken()
        try {
            val waiting = storage.execute(emptyMap(), token) as PendingAction
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            (switch.execute(emptyMap(), RunToken()) as PendingAction).future.get(3, TimeUnit.SECONDS)
            (delay.execute(emptyMap(), RunToken()) as PendingAction).future.get(3, TimeUnit.SECONDS)
            token.cancelled = true; assertTrue(waiting.future.isCompletedExceptionally)
            storage.close(); assertEquals(1L, closed.count)
            release.countDown(); assertTrue(closed.await(3, TimeUnit.SECONDS))
        } finally { release.countDown(); storage.close(); switch.close(); delay.close(); controller.close(); assertTrue(controller.awaitClosed(3000)) }
    }
}
