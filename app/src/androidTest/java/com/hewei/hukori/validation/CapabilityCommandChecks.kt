@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package com.hewei.hukori.validation

import android.content.Context
import com.hewei.hukori.hook.SystemApplicationDirectory
import com.hewei.hukori.hook.SystemDirectoryProfiles
import com.hewei.hukori.hook.SystemRuntimeData
import com.hewei.hukori.hook.SystemVariables
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import com.hewei.hukori.store.RuleCodec
import com.hewei.hukori.store.UserStores
import com.hewei.hukori.store.proto.StoreProto as P
import kotlinx.serialization.json.JsonPrimitive
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Real production engine/store in the owned app, never the device's system RuleEngine. */
internal object CapabilityCommandChecks {
    fun run(context: Context, directory: File): JSONObject {
        check(context.packageName == CapabilityBatchOwnedChecks.PACKAGE)
        val root = File(context.filesDir, "capability-command-${System.nanoTime()}")
        check(!root.exists() && root.mkdirs())
        val users = UserStores(root)
        val variables = SystemVariables(users) { _, _ -> }
        // Both directory objects stay lazy: these command controls do not enumerate users/apps,
        // access the system directory identity, or register listeners.
        val data = SystemRuntimeData(users, { 0 }, variables, { _, _ -> },
            SystemApplicationDirectory(context), SystemDirectoryProfiles(context))
        // No script or shell node is executed. These hosts only dispatch owned native handlers.
        val local = LocalRuntimeHost(null, ShellExecutor())
        val host = object : RuntimeHost by local { override val data = data }
        val entered = ArrayBlockingQueue<String>(16)
        val holds = ConcurrentHashMap<String, CompletableFuture<Any?>>()
        val released = ConcurrentHashMap<String, AtomicInteger>()
        val records = ConcurrentHashMap<String, CompletableFuture<ExecutionRecord>>()
        val after = AtomicInteger()
        val callbackLeases = AtomicInteger()
        val preparationEntered = ArrayBlockingQueue<String>(8)
        val preparationGates = ConcurrentHashMap<String, CompletableFuture<Unit>>()
        val preparationCalls = ConcurrentHashMap<String, AtomicInteger>()
        val preparationClosed = ConcurrentHashMap<String, AtomicInteger>()
        val engines = ArrayList<RuleEngine>(2)
        val workerThreads = CapabilityOwnedThreads()
        val concurrent = ThreadPoolExecutor(2, 2, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue<Runnable>(8),
            workerThreads.factory("HukoriOwnedToggle"))
        val awaitRetired = RuleEngine::class.java.declaredMethods.single {
            it.name.startsWith("awaitRetired") && it.parameterTypes.contentEquals(arrayOf(String::class.java, java.lang.Long.TYPE))
        }.apply { isAccessible = true }
        fun retired(engine: RuleEngine, id: String) { check(awaitRetired.invoke(engine, id, 5000L) == true) }
        fun terminal(engine: RuleEngine, id: String, expected: RunStatus) {
            val record = records.computeIfAbsent(id) { CompletableFuture() }.get(5, TimeUnit.SECONDS)
            check(record.status == expected) { "${record.ruleId}: ${record.status} ${record.error}" }
            retired(engine, id)
        }
        fun engine(name: String) = RuleEngine(name, host = host, changed = {
            if (it.status != RunStatus.RUNNING) records.computeIfAbsent(it.id) { CompletableFuture() }.complete(it)
        }, configureHandlers = { handlers ->
            handlers.register("test.capability.hold", ActionHandler { node, _, token ->
                val key = node.configuration.getValue("key").toString().trim('"')
                val gate = CompletableFuture<Any?>()
                check(holds.putIfAbsent(key, gate) == null)
                val count = released.computeIfAbsent(key) { AtomicInteger() }
                token.ownUntilExecutionEnds(AutoCloseable { count.incrementAndGet() })
                check(entered.offer(key))
                PendingAction(gate) { gate.cancel(false) }
            }, ConditionHandler { true })
            handlers.register("test.capability.after", ActionHandler { _, _, _ -> after.incrementAndGet() }, ConditionHandler { true })
            handlers.registerPrepared("test.capability.preparing", { node ->
                val key = node.configuration.getValue("key").toString().trim('"')
                check(preparationEntered.offer(key))
                preparationGates.getValue(key).get(15, TimeUnit.SECONDS)
                object : PreparedScript {
                    override fun execute(bindings: Map<String, Any?>, token: RunToken): Any =
                        preparationCalls.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
                    override fun close() { preparationClosed.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet() }
                }
            }, ConditionHandler { true })
        }).also(engines::add)
        fun hold(key: String) = ScriptNode(provider = "test.capability.hold", configuration = mapOf("key" to JsonPrimitive(key)))
        fun control(provider: String, target: String = "", operation: String = "ENABLE") = ScriptNode(provider = provider,
            configuration = mapOf("ruleId" to JsonPrimitive(target), "operation" to JsonPrimitive(operation)))
        fun command(id: String, vararg nodes: ScriptNode) = Samples.command().copy(id = id, actions = nodes.toList())
        fun record(id: String) = RuleCodec.decode(requireNotNull(users.get(0).store.rule(id)))
        fun started(key: String) { check(entered.poll(5, TimeUnit.SECONDS) == key) }
        val checks = JSONArray()
        val result = JSONObject().put("passed", false).put("ownedStore", root.path).put("checks", checks)
        var failure: Throwable? = null
        try {
            val a = RuleDefinition(id = "owned-auto-a", name = "同名", enabled = true, actions = listOf(hold("a")))
            val b = a.copy(id = "owned-auto-b", actions = listOf(hold("b")))
            val manual = command("owned-manual", ScriptNode(provider = "test.capability.after"))
            val store = users.get(0).store
            store.commit(P.Mutation.newBuilder().setExpectedGeneration(store.generation())
                .addUpserts(RuleCodec.encode(a)).addUpserts(RuleCodec.encode(b)).addUpserts(RuleCodec.encode(manual)).build())
            local.update { it.copy(rules = listOf(a, b, manual)) }
            val system = engine("owned-command-system")
            val preview = engine("owned-command-preview")
            system.prepareRule(a); system.prepareRule(b)
            val aRun = system.run(a); started("a")
            val bRun = system.run(b); started("b")
            val previewRule = a.copy(actions = listOf(hold("preview")))
            preview.prepareRule(previewRule)
            val previewRun = preview.run(previewRule); started("preview")
            terminal(system, system.run(command("disable-a", control(CommandControls.ENABLED, a.id, "DISABLE"))), RunStatus.SUCCESS)
            check(!record(a.id).enabled && record(b.id).enabled)
            check(system.isRuleRunning(a.id) && system.isRuleRunning(b.id) && preview.isRuleRunning(a.id))
            check(!holds.getValue("a").isDone)
            val generation = store.generation()
            val start = CountDownLatch(1)
            val toggles = List(8) { concurrent.submit(Callable { check(start.await(5, TimeUnit.SECONDS)); data.setEnabledOperation(a.id, "TOGGLE") }) }
            start.countDown(); toggles.forEach { it.get(5, TimeUnit.SECONDS) }
            check(!record(a.id).enabled && record(b.id).enabled && store.generation() == generation + 8)
            terminal(system, system.run(command("enable-a", control(CommandControls.ENABLED, a.id))), RunStatus.SUCCESS)
            terminal(system, system.run(command("reject-manual", control(CommandControls.ENABLED, manual.id))), RunStatus.FAILED)
            check(record(a.id).enabled && record(b.id).enabled && record(manual.id).isCommand)
            checks.put("production-enable-disable-and-8-concurrent-store-toggles-preserve-running-instances")
            val notifications = (1..2).map { index ->
                val key = "notice-$index"
                val publication = NotificationPublication(NotificationHandle(0, a.id, "node-$index", key, NotificationPublisher.APP), NotificationSpec())
                system.runNotificationCallbacks(publication, listOf(DialogActionStep(node = hold(key))), "",
                    AutoCloseable { callbackLeases.incrementAndGet() }).also { started(key) }
            }
            terminal(system, system.run(command("stop-a", control(CommandControls.STOP_RULE, a.id))), RunStatus.SUCCESS)
            (listOf(aRun) + notifications).forEach { terminal(system, it, RunStatus.CANCELLED) }
            check(callbackLeases.get() == 2)
            listOf("a", "notice-1", "notice-2").forEach { check(released.getValue(it).get() == 1) }
            check(system.isRuleRunning(b.id) && preview.isRuleRunning(a.id))
            check(!holds.getValue("b").isDone && !holds.getValue("preview").isDone)
            terminal(system, system.run(command("stop-a-again", control(CommandControls.STOP_RULE, a.id))), RunStatus.SUCCESS)
            check(record(a.id).enabled && record(b.id).enabled)
            checks.put("stop-id-cancels-all-current-owner-instances-once-and-preserves-other-id-and-preview")
            val self = system.run(command("stop-everything", control(CommandControls.STOP_ALL), ScriptNode(provider = "test.capability.after")))
            terminal(system, self, RunStatus.CANCELLED); terminal(system, bRun, RunStatus.CANCELLED)
            check(after.get() == 0 && preview.isRuleRunning(a.id) && !holds.getValue("preview").isDone)
            val later = a.copy(actions = listOf(hold("later")))
            system.prepareRule(later)
            val laterRun = system.run(later); started("later")
            check(!holds.getValue("later").isDone)
            holds.getValue("later").complete(true); holds.getValue("preview").complete(true)
            terminal(system, laterRun, RunStatus.SUCCESS); terminal(preview, previewRun, RunStatus.SUCCESS)
            check(listOf("b", "later", "preview").all { released.getValue(it).get() == 1 })
            checks.put("stop-all-includes-self-skips-next-node-and-permits-later-same-id-instance")
            for (provider in listOf(CommandControls.STOP_RULE, CommandControls.STOP_ALL)) {
                val key = "preparing-$provider"
                val gate = CompletableFuture<Unit>(); preparationGates[key] = gate
                val leaseCount = AtomicInteger()
                fun preparingInstance(suffix: String): String = system.runNotificationCallbacks(
                    NotificationPublication(NotificationHandle(0, a.id, key, "$key-$suffix", NotificationPublisher.APP), NotificationSpec()),
                    listOf(DialogActionStep(node = ScriptNode(provider = "test.capability.preparing",
                        configuration = mapOf("key" to JsonPrimitive(key))))), "", AutoCloseable { leaseCount.incrementAndGet() })
                val pending = concurrent.submit<String> { preparingInstance("before-stop") }
                check(preparationEntered.poll(5, TimeUnit.SECONDS) == key)
                terminal(system, system.run(command("stop-preparing-$provider", control(provider, a.id))),
                    if(provider == CommandControls.STOP_ALL) RunStatus.CANCELLED else RunStatus.SUCCESS)
                check((preparationClosed[key]?.get() ?: 0) == 0 && leaseCount.get() == 0)
                gate.complete(Unit)
                terminal(system, pending.get(5, TimeUnit.SECONDS), RunStatus.CANCELLED)
                check((preparationCalls[key]?.get() ?: 0) == 0)
                check(preparationClosed.getValue(key).get() == 1 && leaseCount.get() == 1)
                terminal(system, preparingInstance("after-stop"), RunStatus.SUCCESS)
                check(preparationEntered.poll(5, TimeUnit.SECONDS) == key)
                check(preparationCalls.getValue(key).get() == 1)
                check(preparationClosed.getValue(key).get() == 2 && leaseCount.get() == 2)
                checks.put("$provider-cancels-admitted-preparation-without-running-it-or-cancelling-later-instance")
            }
            result.put("checks", checks).put("passed", true)
        } catch (error: Throwable) { failure = error; result.put("error", error.stackTraceToString()); throw error }
        finally {
            var cleanupFailure: Throwable? = null
            fun attempt(block: () -> Unit) { try { block() } catch (error: Throwable) {
                val previous = cleanupFailure
                if (previous == null) cleanupFailure = error else previous.addSuppressed(error)
            } }
            holds.values.forEach { it.complete(true) }
            preparationGates.values.forEach { it.complete(Unit) }
            engines.forEach { attempt { it.close() } }
            concurrent.shutdown()
            var exited = true
            engines.forEach { engine -> attempt { val closed = engine.awaitClosed(5000); exited = exited && closed; check(closed) } }
            attempt { val closed = concurrent.awaitTermination(5, TimeUnit.SECONDS); exited = exited && closed; check(closed) }
            attempt { val closed = workerThreads.awaitExited(5000); exited = exited && closed; check(closed) { "Owned toggle threads have not exited" } }
            if (cleanupFailure != null) exited = false
            if (exited) {
                attempt { local.close() }; attempt { data.close() }; attempt { variables.close() }; attempt { users.close() }
                if (cleanupFailure == null && failure == null) attempt {
                    UserStores(root).use { reopened ->
                        val store = reopened.get(0).store
                        for (id in listOf("owned-auto-a", "owned-auto-b")) check(RuleCodec.decode(requireNotNull(store.rule(id))).enabled)
                    }
                    checks.put("production-sqlite-enabled-flags-survive-close-and-reopen")
                }
            }
            result.put("enginesAndWorkersExited", exited).put("cleanupCompleted", cleanupFailure == null)
                .put("boundary", "Owned ART engines and private production SQLite; not system-runtime, cross-user or performance acceptance")
            cleanupFailure?.let { result.put("passed", false).put("cleanupError", it.stackTraceToString()) }
            File(directory, "command-controls.json").writeText(result.toString(2))
            cleanupFailure?.let { error -> val previous = failure; if (previous == null) throw error else previous.addSuppressed(error) }
        }
        return result
    }
}
