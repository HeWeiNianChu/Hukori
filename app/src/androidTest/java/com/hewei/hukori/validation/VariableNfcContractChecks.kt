package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Real ART/engine contracts using owned data and a private store. No system service or Hook. */
object VariableNfcContractChecks {
    @JvmStatic fun run(runner: Instrumentation) {
        val results = Bundle()
        val passed = ArrayList<String>()
        fun test(name: String, body: () -> Unit) {
            body()
            passed += name
            runner.sendStatus(0, Bundle().apply { putString("ownedContract", name); putString("result", "PASS") })
        }
        try {
            test("committed_variable_snapshots") { variableSnapshots(); variableWriteEntrypoints(); managementWrites(runner) }
            test("feedback_reentry_and_stop") { feedback(false) }
            test("feedback_reentry_and_disable") { feedback(true) }
            test("trusted_trigger_tags") { triggerTags(); nestedTriggerTags() }
            test("nfc_uid_matching_only", ::nfcUid)
            test("shortcut_submission_no_retry_with_owned_port", ::shortcutSubmission)
            test("capture_cancel_and_physical_retirement", ::captureRetirement)
            results.putString("variableNfcContracts", "PASS ${passed.size}: ${passed.joinToString()}")
            results.putString("scope", "owned ART/memory/private-store contracts; no NFC discovery, system shortcut launch, Hook activation or comparative performance")
            runner.finish(Activity.RESULT_OK, results)
        } catch (error: Throwable) {
            results.putString("variableNfcContracts", "FAIL after ${passed.joinToString()}: ${android.util.Log.getStackTraceString(error)}")
            runner.finish(Activity.RESULT_CANCELED, results)
        }
    }

    private fun variableSnapshots() {
        val persistence = object : VariablePersistence {
            override fun load(owner: String) = if (owner.isEmpty()) mapOf("seed" to VariableValue("loaded")) else emptyMap()
            override fun save(changes: List<VariableChange>) {}
        }
        val registry = VariableRegistry(persistence)
        try {
            val seen = LinkedBlockingQueue<VariableOccurrence>()
            registry.occurrences.subscribe(seen::add).use {
                registry.set(registry.global, "seed", "loaded")
                registry.create(registry.global, "count", VariableKind.INT, 1L)
                registry.set(registry.global, "count", 1L)
                registry.edit(registry.global, "count", "renamed", VariableValue(type = VariableType.INT64, scalar = "2"))
                registry.delete(registry.global, "renamed")
                registry.create(registry.command(RuleDefinition(id = "owned-local")), "private", VariableKind.STRING, "local")
                registry.set(registry.global, "seed", "sentinel")
                val rows = List(4) { requireNotNull(seen.poll(5, TimeUnit.SECONDS)) { "missing occurrence" } }
                check(rows.map { it.values.getValue("operation").jsonPrimitive.content } == listOf("ADD", "RENAME", "DELETE", "UPDATE"))
                check(rows[1].values["oldValue"] == JsonPrimitive(1L) && rows[1].values["newValue"] == JsonPrimitive(2L))
                check(rows[1].values["oldName"] == JsonPrimitive("count"))
                check(rows[2].values["newValueStatus"] == JsonPrimitive("MISSING"))
                check(rows.zipWithNext().all { it.first.revision < it.second.revision })
                check(seen.poll() == null)
            }
        } finally {
            registry.close()
            check(registry.awaitClosed(5000)) { "variable workers did not retire" }
        }
    }

    private fun feedback(disable: Boolean) {
        val host = LocalRuntimeHost(null, ShellExecutor("/system/bin/sh"))
        val registry = host.variables
        registry.create(registry.global, "a", VariableKind.INT, 0L)
        registry.create(registry.global, "b", VariableKind.INT, 0L)
        fun rule(id: String, watch: String, write: String) = RuleDefinition(id = id, name = id, hook = null, enabled = true,
            triggers = listOf(TriggerInstance(id = "trigger-$id", tag = id,
                spec = TriggerSpec(VariableTriggers.ID, configuration = mapOf("name" to JsonPrimitive(watch))))),
            actions = listOf(ScriptNode(provider = "owned.feedback", configuration = mapOf("write" to JsonPrimitive(write)))))
        val rules = listOf(rule("A", "a", "b"), rule("B", "b", "a"))
        val router = TriggerRouter().apply { replace(rules, 1) }
        val count = AtomicInteger()
        val successes = CountDownLatch(8)
        val inTransit = CountDownLatch(1)
        val release = CountDownLatch(1)
        val delivered = CountDownLatch(1)
        val causes = CopyOnWriteArrayList<VariableFeedback>()
        val errors = LinkedBlockingQueue<ExecutionRecord>()
        val engine = RuleEngine("owned-art-feedback", host = host,
            changed = { if (it.status == RunStatus.SUCCESS) successes.countDown() else if (it.status != RunStatus.RUNNING) errors.add(it) },
            configureHandlers = { handlers ->
                handlers.register("owned.feedback", ActionHandler { node, _, token ->
                    token.check(); count.incrementAndGet()
                    registry.modify(registry.global, node.configuration.getValue("write").jsonPrimitive.content, "Plus1", null)
                    true
                }, ConditionHandler { it == true })
            })
        var subscription: AutoCloseable? = null
        try {
            rules.forEach(engine::prepareRule)
            subscription = registry.occurrences.subscribe { occurrence ->
                causes += occurrence.feedback
                if (causes.size == 9) { inTransit.countDown(); check(release.await(15, TimeUnit.SECONDS)) }
                val view = router.plan
                router.dispatch(occurrence.event(0), view) { r, event -> engine.enqueueVariableTrigger(r, event, occurrence.feedback) { router.plan === view } }
                if (causes.size == 9) delivered.countDown()
            }
            registry.modify(registry.global, "a", "Plus1", null)
            check(inTransit.await(15, TimeUnit.SECONDS) && successes.await(5, TimeUnit.SECONDS)) { "feedback did not reenter" }
            check(count.get() == 8 && errors.isEmpty()) { "feedback execution failed: $errors" }
            check(causes.all { it === causes.first() } && !causes.first().cancelled)
            if (disable) { router.replace(listOf(rules[1]), 2); engine.forgetRule("A") } else engine.cancelRule("A")
            check(causes.first().cancelled)
            release.countDown()
            check(delivered.await(5, TimeUnit.SECONDS))
        } finally {
            release.countDown(); subscription?.close(); engine.close()
            val retired = engine.awaitClosed(5000)
            host.close()
            check(registry.awaitClosed(5000) && retired) { "feedback resources did not retire" }
        }
        check(count.get() == 8) { "cancelled feedback continued" }
    }

    private fun triggerTags() {
        val a = TriggerInstance(id = "a", tag = "first", spec = TriggerSpec(VariableTriggers.ID))
        val b = a.copy(id = "b", tag = "second")
        val disabled = a.copy(id = "c", tag = "disabled", enabled = false)
        val condition = ScriptNode(provider = TriggerTags.CONDITION, configuration = mapOf("tag" to JsonPrimitive("second")))
        val rule = RuleDefinition(hook = null, enabled = true, triggers = listOf(a, b, disabled),
            conditions = listOf(condition), actions = listOf(ScriptNode(provider = "owned.result")))
        val router = TriggerRouter().apply { replace(listOf(rule), 1) }
        val events = ArrayList<TriggerEvent>()
        router.dispatch(TriggerEvent(provider = VariableTriggers.ID, userId = 0, triggerTags = listOf("spoof"),
            values = mapOf("name" to JsonPrimitive("x")))) { _, event -> events += event }
        check(events.size == 1 && events.single().triggerIds == listOf("a", "b") && events.single().triggerTags == listOf("first", "second"))
        val host = LocalRuntimeHost(null, ShellExecutor("/system/bin/sh"))
        val finished = LinkedBlockingQueue<ExecutionRecord>()
        val engine = RuleEngine("owned-art-tags", host = host, changed = { if (it.status != RunStatus.RUNNING) finished.add(it) },
            configureHandlers = { it.register("owned.result", ActionHandler { _, _, _ -> true }, ConditionHandler { it == true }) })
        try {
            fun execute(source: TriggerEvent?, invert: Boolean): RunStatus {
                val current = rule.copy(conditions = listOf(condition.copy(invert = invert)))
                engine.prepareRule(current)
                engine.run(current, mapOf("triggerTags" to listOf("second"), "__hukori_event_json" to Wire.json.encodeToString(events.single())), triggerEvent = source)
                return requireNotNull(finished.poll(10, TimeUnit.SECONDS)).status
            }
            check(execute(events.single(), false) == RunStatus.SUCCESS)
            check(execute(null, false) == RunStatus.NOT_MATCHED)
            check(execute(null, true) == RunStatus.SUCCESS)
        } finally {
            engine.close(); val retired = engine.awaitClosed(5000); host.close()
            check(host.variables.awaitClosed(5000) && retired)
        }
    }

    private fun nfcUid() {
        val event = TriggerEvent(provider = NfcTriggers.ID, userId = 0, values = mapOf("uid" to JsonPrimitive("04AABB00")))
        check(NfcTriggers.matches(TriggerSpec(NfcTriggers.ID), event))
        check(NfcTriggers.matches(TriggerSpec(NfcTriggers.ID, configuration = mapOf("uid" to JsonPrimitive("04-aa:bb 00"))), event))
        check(!NfcTriggers.matches(TriggerSpec(NfcTriggers.ID), event.copy(truncated = true)))
        check(!NfcTriggers.matches(TriggerSpec(NfcTriggers.ID), event.copy(values = mapOf("uid" to JsonPrimitive("")))))
        listOf("F", "0XAF", "GH", "F".repeat(130)).forEach { check(runCatching { NfcTriggers.normalize(it) }.isFailure) }
    }

    private fun shortcutSubmission() {
        for (mode in listOf("accepted", "refused", "unknown")) {
            val calls = AtomicInteger()
            val finished = LinkedBlockingQueue<ExecutionRecord>()
            val host = LocalRuntimeHost(null, ShellExecutor("/system/bin/sh"))
            val target = ShortcutTarget(packageName = "owned.example", id = "x", userId = 0)
            val rule = RuleDefinition(hook = null, actions = listOf(ScriptNode(provider = ShortcutCapabilities.APP,
                configuration = ShortcutCapabilities.configuration(target)), ScriptNode(provider = "owned.check")))
            val engine = RuleEngine("owned-art-shortcuts", host = host, changed = { if (it.status != RunStatus.RUNNING) finished.add(it) }, configureHandlers = {
                ShortcutRuntime.register(it, host, ShortcutPort { actual, token ->
                    check(target == actual); token.check(); calls.incrementAndGet()
                    if (mode == "unknown") error("owned unknown outcome")
                    mode == "accepted"
                })
                it.register("owned.check", ActionHandler { _, bindings, _ -> check((bindings["result"] as Map<*, *>)["status"] == "SUBMITTED"); true }, ConditionHandler { it == true })
            })
            try {
                engine.prepareRule(rule); engine.run(rule)
                val record = requireNotNull(finished.poll(10, TimeUnit.SECONDS))
                check(calls.get() == 1)
                check((record.status == RunStatus.SUCCESS) == (mode == "accepted")) { record.toString() }
            } finally {
                engine.close(); val retired = engine.awaitClosed(5000); host.close()
                check(host.variables.awaitClosed(5000) && retired)
            }
        }
    }

    private fun captureRetirement() {
        val timer = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
        val captures = CapabilityCaptures(timer) {}
        val entered = CountDownLatch(1)
        val release = Semaphore(0)
        val callbacks = AtomicInteger()
        try {
            captures.start("cancelled", CapabilityCaptureRequest("NFC"), 0, { error("cancelled callback") }) {}
            val old = captures.interested("NFC", 0)
            captures.cancel("cancelled")
            captures.complete(old, CapabilityCaptureResult("CAPTURED", uid = "00"))
            check(captures.outstanding() == 0)
            captures.start("busy", CapabilityCaptureRequest("NFC"), 0, { callbacks.incrementAndGet(); entered.countDown(); release.acquireUninterruptibly() }) {}
            captures.complete(listOf("busy"), CapabilityCaptureResult("CAPTURED", uid = "00"))
            check(entered.await(5, TimeUnit.SECONDS))
            repeat(7) { captures.start("queued-$it", CapabilityCaptureRequest("NFC"), 0, { callbacks.incrementAndGet() }) {} }
            check(captures.outstanding() == 8)
            check(runCatching { captures.start("overflow", CapabilityCaptureRequest("NFC"), 0, {}) {} }.isFailure)
            captures.complete((0..6).map { "queued-$it" }, CapabilityCaptureResult("CAPTURED", uid = "00"))
            captures.close()
            check(!captures.awaitClosed(10) && !captures.idle())
            release.release()
            check(captures.awaitClosed(5000) && captures.idle() && captures.outstanding() == 0 && callbacks.get() == 1)
        } finally {
            release.release(); captures.close(); val retired = captures.awaitClosed(5000)
            timer.shutdownNow()
            check(timer.awaitTermination(5, TimeUnit.SECONDS) && retired)
        }
    }

    private fun nestedTriggerTags() {
        for (trusted in listOf(false, true)) {
            val host = LocalRuntimeHost(null, ShellExecutor("/system/bin/sh"))
            val finished = LinkedBlockingQueue<ExecutionRecord>()
            val seen = CopyOnWriteArrayList<String>()
            fun branch(label: String): ScriptNode {
                val condition = ScriptNode(provider = TriggerTags.CONDITION, configuration = mapOf("tag" to JsonPrimitive("real")))
                val mark = ScriptNode(provider = "owned.tag-mark", configuration = mapOf("label" to JsonPrimitive(label)))
                val branch = FlowBranch(condition = FlowCondition(node = condition), block = FlowBlock(listOf(mark)))
                return ScriptNode(provider = FlowCapabilities.IF, configuration = FlowCapabilities.config(FlowSpec(branches = listOf(branch))))
            }
            fun domain(vararg nodes: ScriptNode) = ScriptNode(provider = ExecutionDomains.ACTION,
                configuration = ExecutionDomains.config(ExecutionDomainSpec(FlowExecution.PARALLEL, nodes.toList())))
            val saved = RuleDefinition(id = "owned-tag-child", hook = null, actions = listOf(branch("saved")))
            host.update { it.copy(rules = listOf(saved)) }
            val trigger = TriggerInstance(id = "origin", tag = "real", spec = TriggerSpec(VariableTriggers.ID))
            val rule = RuleDefinition(hook = null, triggers = listOf(trigger), actions = listOf(domain(
                branch("domain"), domain(branch("nested-a"), branch("nested-b")), ScriptNode(provider = "owned.tag-callback"))))
            val engine = RuleEngine("owned-nested-tags", host = host,
                changed = { if (it.status != RunStatus.RUNNING) finished.add(it) }, configureHandlers = { handlers ->
                    handlers.register("owned.tag-mark", ActionHandler { node, _, token ->
                        token.check() // The actual trigger.tag condition above proves provenance without internal API access.
                        seen += node.configuration.getValue("label").jsonPrimitive.content
                        true
                    }, ConditionHandler { it == true })
                    handlers.register("owned.tag-callback", ActionHandler { _, _, _ ->
                        DialogResult(DialogSpec(), DialogReply("confirmed"), emptyMap(), listOf(
                            DialogActionStep(node = branch("inline")), DialogActionStep(commandId = saved.id)))
                    }, ConditionHandler { false })
                })
            try {
                engine.prepareRule(rule)
                val event = TriggerEvent(provider = VariableTriggers.ID, userId = 0,
                    triggerIds = listOf(trigger.id), triggerTags = listOf("forged"))
                engine.run(rule, mapOf("triggerTags" to listOf("real"), "__hukori_event_json" to Wire.json.encodeToString(event)),
                    triggerEvent = event.takeIf { trusted })
                val result = requireNotNull(finished.poll(10, TimeUnit.SECONDS)) { "nested tags timed out" }
                check(result.status == RunStatus.SUCCESS) { result.error.orEmpty() }
                val expected = if (trusted) setOf("domain", "nested-a", "nested-b", "inline", "saved") else emptySet()
                check(seen.toSet() == expected && seen.size == expected.size) { "trusted=$trusted labels=$seen" }
            } finally {
                engine.close(); val retired = engine.awaitClosed(5000); host.close()
                check(host.variables.awaitClosed(5000) && retired)
            }
        }
    }

    private fun variableWriteEntrypoints() {
        val host = LocalRuntimeHost(null, ShellExecutor("/system/bin/sh"))
        val rows = LinkedBlockingQueue<VariableOccurrence>()
        val finished = LinkedBlockingQueue<ExecutionRecord>()
        val registry = host.variables
        fun native(op: String, vararg fields: Pair<String, JsonElement>) = ScriptNode(provider = "variable.global.$op",
            configuration = mapOf("name" to JsonPrimitive("native"), *fields))
        val rule = RuleDefinition(hook = null, actions = listOf(
            native("create", "type" to JsonPrimitive("Int"), "hasValue" to JsonPrimitive(true), "value" to JsonPrimitive("1")),
            native("update", "operation" to JsonPrimitive("Plus1")),
            native("set", "value" to JsonPrimitive("2")),
            native("clear"), native("delete"),
            ScriptNode(source = "hukori.createGlobalVar('script','Int',3n); hukori.setGlobalVar('script',3n); hukori.updateGlobalVar('script','Plus1'); hukori.clearGlobalVar('script'); hukori.deleteGlobalVar('script'); true;"),
            ScriptNode(language = Language.MVEL, source = "hukori.createGlobalVar('mvel','String','before'); hukori.setGlobalVar('mvel','after'); hukori.deleteGlobalVar('mvel'); true;"),
            ScriptNode(source = "shortx.writeGlobalVar('legacy','before'); shortx.writeGlobalVar('legacy','after'); hukori.deleteGlobalVar('legacy'); true;"),
            ScriptNode(source = "hukori.createGlobalVar('dictionary','Dictionary',{}); hukori.setGlobalDictionaryValue('dictionary','key',1n); hukori.setGlobalDictionaryValue('dictionary','key',1n); hukori.removeGlobalDictionaryValue('dictionary','key'); hukori.deleteGlobalVar('dictionary'); hukori.createCommandParam('private','String','local'); true;")))
        val engine = RuleEngine("owned-variable-entries", host = host,
            changed = { if (it.status != RunStatus.RUNNING) finished.add(it) })
        try {
            registry.occurrences.subscribe(rows::add).use {
                engine.prepareRule(rule); engine.run(rule)
                val result = requireNotNull(finished.poll(20, TimeUnit.SECONDS)) { "variable entrypoints timed out" }
                check(result.status == RunStatus.SUCCESS) { result.error.orEmpty() }
                registry.create(registry.global, "sentinel", VariableKind.STRING, "done")
                val expected = listOf("native", "script").flatMap { name ->
                    listOf("ADD", "UPDATE", "UPDATE", "DELETE").map { name to it }
                } + listOf("mvel", "legacy").flatMap { name -> listOf("ADD", "UPDATE", "DELETE").map { name to it } } +
                    listOf("ADD", "UPDATE", "UPDATE", "DELETE").map { "dictionary" to it } + ("sentinel" to "ADD")
                val actual = List(expected.size) { requireNotNull(rows.poll(5, TimeUnit.SECONDS)) { "missing variable event $it" } }
                check(actual.map { it.values.getValue("name").jsonPrimitive.content to it.values.getValue("operation").jsonPrimitive.content } == expected)
                check(actual.zipWithNext().all { it.first.revision < it.second.revision } && rows.poll() == null)
                check(actual.dropLast(1).all { it.feedback === actual.first().feedback }) { "write entry lost feedback identity" }
                check(actual[2].values["newValueStatus"] == JsonPrimitive("UNSET"))
            }
        } finally {
            engine.close(); val retired = engine.awaitClosed(5000); host.close()
            check(registry.awaitClosed(5000) && retired)
        }
    }

    private fun managementWrites(runner: Instrumentation) {
        val root = java.io.File(runner.targetContext.cacheDir, "hukori-variable-contract-${java.util.UUID.randomUUID()}")
        com.hewei.hukori.store.UserStores(root).use { stores ->
            com.hewei.hukori.hook.SystemVariables(stores) { _, _ -> }.use { service ->
                val endpoint = com.hewei.hukori.ipc.StoreEndpoint(stores, { 0 }, parallel = true,
                    variableRequest = { user, request -> service.request(user, request) },
                    variableCommit = service::commit, flushVariables = service::flush, resetVariables = service::reset)
                try {
                    val client = com.hewei.hukori.ipc.StoreClient(endpoint, 0)
                    val registry = service.registry(0)
                    val rows = LinkedBlockingQueue<VariableOccurrence>()
                    registry.occurrences.subscribe(rows::add).use {
                        fun write(request: VariableRequest) { check(client.variables(request).result == true) }
                        write(VariableRequest("define", name = "managed", value = VariableValue("1", type = VariableType.INT64), createOnly = true))
                        write(VariableRequest("set", name = "managed", value = VariableValue("1", type = VariableType.INT64)))
                        write(VariableRequest("edit", name = "managed", nextName = "renamed", value = VariableValue("2", type = VariableType.INT64)))
                        write(VariableRequest("define", name = "renamed", value = VariableValue("2")))
                        write(VariableRequest("clear", name = "renamed"))
                        write(VariableRequest("delete", name = "renamed"))
                        write(VariableRequest("define", name = "sentinel", value = VariableValue("done"), createOnly = true))
                        val actual = List(6) { requireNotNull(rows.poll(5, TimeUnit.SECONDS)) { "missing management event $it" } }
                        check(actual.map { it.values.getValue("operation").jsonPrimitive.content } == listOf("ADD", "RENAME", "UPDATE", "UPDATE", "DELETE", "ADD"))
                        check(actual[1].values["oldName"] == JsonPrimitive("managed") && actual[1].values["newValue"] == JsonPrimitive(2L))
                        check(actual[2].values["oldType"] == JsonPrimitive("Int") && actual[2].values["newType"] == JsonPrimitive("String"))
                        check(actual.zipWithNext().all { it.first.revision < it.second.revision } && rows.poll() == null)
                    }
                } finally {
                    endpoint.close()
                    check(endpoint.awaitClosed(5000)) { "owned store endpoint did not retire" }
                }
            }
        }
    }
}
