package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Exercise the real waiter, registry event stream and isolated condition children.
 * The fixture captures only this invocation's local registry. It commits transitions
 * while the platform seed is blocked, without polling or executing a system action. */
class WaitLocalDomainSnapshotTest {
    private class Port : ConditionObservationPort {
        val registered = CompletableFuture<WaitObservationRequest>()
        val seed = CompletableFuture<WaitUpdate>()
        val closed = AtomicInteger()
        override fun supports(provider: String) = provider == StateConditions.SCREEN_ON
        override fun subscribe(request: WaitObservationRequest, publish: (WaitUpdate) -> Unit): WaitObservationLease {
            registered.complete(request)
            return object : WaitObservationLease {
                override val initial = seed
                override fun close() { closed.incrementAndGet() }
            }
        }
        fun ready() {
            seed.complete(WaitUpdate(samples = registered.getNow(null)?.conditions.orEmpty().associate {
                it.id to ObservedCondition { _, _ -> false }
            }))
        }
    }

    @Test fun parallelNativeConditionsReadTransientLocalCommit() = verify(script = false, nested = false)
    @Test fun parallelScriptAliasesReadTransientLocalCommit() = verify(script = true, nested = false)
    @Test fun nestedParallelConditionsRebindEveryLocalRegistry() = verify(script = false, nested = true)
    @Test fun parallelConditionsPreserveObservedLocalDeletion() = verify(script = false, nested = true, deleted = true)

    private fun verify(script: Boolean, nested: Boolean, deleted: Boolean = false) {
        LocalRuntimeHost(null, ShellExecutor("/bin/sh")).use { local ->
            val port = Port()
            val host = object : RuntimeHost by local { override val conditionObservations = port }
            val captured = CompletableFuture<VariableRegistry>()
            val done = CompletableFuture<ExecutionRecord>()
            val engine = RuleEngine("wait-local-domain", host = host, configureHandlers = { handlers ->
                handlers.register("fixture.capture.locals", ActionHandler { _, bindings, _ ->
                    captured.complete(bindings["__hukori_locals"] as VariableRegistry)
                    true
                }, ConditionHandler { false })
                handlers.register(StateConditions.SCREEN_ON,
                    ActionHandler { _, _, _ -> error("must use observed platform state") }, ConditionHandler { it == true })
            }, changed = { if (it.status != RunStatus.RUNNING) done.complete(it) })
            var locals: VariableRegistry? = null
            try {
                val leaf = if (script) ScriptNode(language = Language.MVEL, source = "localVarOf\$flag == 'true'")
                else ScriptNode(provider = "variable.local.compare", configuration = mapOf(
                    "name" to JsonPrimitive("flag"),
                    "operation" to JsonPrimitive(if (deleted) "IsNotExists" else "EqualTo"),
                    "value" to JsonPrimitive("true")))
                fun scope(group: FlowCondition) = FlowCondition(node = ScriptNode(provider = ExecutionDomains.CONDITION,
                    configuration = ExecutionDomains.config(ExecutionDomainSpec(execution = FlowExecution.PARALLEL, condition = group))))
                val actual = if (nested) scope(FlowCondition(children = listOf(
                    FlowCondition(node = leaf), FlowCondition(node = leaf.copy(id = "second-local-check")))))
                else FlowCondition(node = leaf)
                val target = scope(FlowCondition(mode = ConditionMode.ANY, children = listOf(
                    actual, FlowCondition(node = ScriptNode(provider = StateConditions.SCREEN_ON)))))
                val wake = if (script) listOf(TriggerInstance(spec = TriggerSpec(Providers.BROADCAST,
                    broadcast = BroadcastSpec(setOf("hukori.test.LOCAL_WAKE"))))) else emptyList()
                val wait = ControlCapabilities.withWait(ScriptNode(provider = ControlCapabilities.WAIT),
                    WaitUntilSpec(condition = target, wakeEvents = wake))
                val rule = RuleDefinition(hook = null,
                    locals = mapOf("flag" to VariableValue("false", type = VariableType.BOOLEAN)),
                    actions = listOf(ScriptNode(provider = "fixture.capture.locals"), wait,
                        ScriptNode(id = "continued", language = Language.MVEL, source = "true")))
                engine.prepareRule(rule)
                engine.run(rule)
                locals = captured.get(3, TimeUnit.SECONDS)
                port.registered.get(3, TimeUnit.SECONDS)
                assertEquals(1, locals.stateSubscriptionCount)
                if (deleted) {
                    locals.delete(locals.global, "flag")
                    locals.create(locals.global, "flag", VariableKind.BOOLEAN, false)
                } else {
                    locals.set(locals.global, "flag", true)
                    locals.set(locals.global, "flag", false)
                }
                port.ready()
                val result = done.get(5, TimeUnit.SECONDS)
                assertEquals(result.error, RunStatus.SUCCESS, result.status)
                assertTrue(result.steps.any { it.nodeId == "continued" })
                assertFalse(result.steps.any { it.condition })
            } finally {
                port.ready()
                engine.close()
                assertTrue("wait resources must actually retire", engine.awaitClosed(5000))
            }
            assertEquals(0, locals!!.stateSubscriptionCount)
            assertEquals(1, port.closed.get())
        }
    }
}
