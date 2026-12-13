package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ApplicationPackageTargetRuntimeTest {
    private open class Data : RuntimeData {
        var settings = ApplicationSetCapabilities.create(ApplicationSetsSettings(), "Work", listOf("set.first", "explicit.app"), "work")
        var afterRead: () -> Unit = {}
        var directoryReads = 0
        override fun configuration() = RuleSnapshot()
        override fun rule(id: String): RuleDefinition? = null
        override fun query(command: Boolean, title: String, description: String?) = emptyList<String>()
        override fun setEnabled(id: String, enabled: Boolean) = Unit
        override fun updateVariables(change: (Map<String, VariableValue>) -> Map<String, VariableValue>) = Unit
        override fun applicationSetSettings() = settings.also { afterRead() }
        override fun installedApplications(checkActive: () -> Unit): List<InstalledApplication> {
            checkActive(); directoryReads++
            return (0..300).map { InstalledApplication("installed.app$it", "App $it", false) }
        }
    }
    private class Host(private val base: LocalRuntimeHost, override val data: RuntimeData) : RuntimeHost by base, AutoCloseable {
        var scope = 0L
        override fun executionScope() = scope
        override fun checkScope(scope: Long) { check(scope == this.scope) { "scope changed" } }
        override fun close() = base.close()
    }
    private fun node(provider: String, sets: String = "work", packages: String = "explicit.app") = ScriptNode(provider = provider,
        configuration = mapOf(requireNotNull(ApplicationPackageTargets.packageKey(provider)) to JsonPrimitive(packages),
            "applicationSetIds" to JsonPrimitive(sets)))
    private fun token() = RunToken().apply { executionScope = 0 }
    private fun result(value: Any?): Any? = if(value is PendingAction) value.future.get(5, TimeUnit.SECONDS) else value
    private fun packages(plan: SystemControlPlan) = if(plan.provider in ApplicationCapabilities.providers)
        ApplicationCapabilities.packages(plan) else ApplicationServices.packages(plan)

    @Test fun everyPreparedProviderResolvesTheLatestStableUnionAndRejectsDeletedRefsBeforeBinding() {
        for(provider in ApplicationPackageTargets.providers) {
            val data = Data()
            Host(LocalRuntimeHost(null, ShellExecutor("/bin/sh")), data).use { host ->
                val seen = mutableListOf<List<String>>()
                val calls = AtomicInteger()
                val controller = SystemControlController(SystemControlBackend { _, _ -> object : SystemControlBinding {
                    override fun execute(plan: SystemControlPlan, token: RunToken): Any { calls.incrementAndGet(); seen += packages(plan); return true }
                    override fun read(plan: SystemControlPlan, token: RunToken): Any = execute(plan, token)
                    override fun matches(plan: SystemControlPlan, value: Any) = value as Boolean
                } }, { 0 })
                val prepared = controller.prepareNode(node(provider), host)
                try {
                    assertTrue(result(prepared.execute(emptyMap(), token())) as Boolean)
                    assertEquals(listOf("explicit.app", "set.first"), seen.last())
                    val first = seen.last()
                    data.settings = ApplicationSetCapabilities.remove(data.settings, "work", setOf("set.first"))
                    data.settings = ApplicationSetCapabilities.add(data.settings, "work", listOf("set.second"))
                    assertTrue(result(prepared.execute(emptyMap(), token())) as Boolean)
                    assertEquals(listOf("explicit.app", "set.second"), seen.last())
                    assertEquals(listOf("explicit.app", "set.first"), first)
                    assertEquals(0, data.directoryReads)
                    data.settings = ApplicationSetsSettings()
                    val expectedException: Class<out RuntimeException> = if (provider in SystemControls.conditions) {
                        CapabilityUnavailable::class.java
                    } else {
                        IllegalArgumentException::class.java
                    }
                    assertThrows(expectedException) {
                        prepared.execute(emptyMap(), token())
                    }
                    assertEquals(2, calls.get())
                } finally { prepared.close(); controller.close(); assertTrue(controller.awaitClosed(3000)) }
            }
        }
    }

    @Test fun builtinExpansionExceedsExplicitBudgetsAndCancellationOrUserChangeStopsBeforeEffects() {
        for(provider in ApplicationPackageTargets.providers) {
            val data = Data()
            Host(LocalRuntimeHost(null, ShellExecutor("/bin/sh")), data).use { host ->
                val plan = SystemControls.parse(node(provider, "all", ""))
                assertEquals(301, packages(ApplicationPackageTargetRuntime.resolve(plan, host, token())).size)
                val cancelled = token()
                data.afterRead = { cancelled.cancelled = true }
                assertThrows(java.util.concurrent.CancellationException::class.java) { ApplicationPackageTargetRuntime.resolve(plan, host, cancelled) }
                data.afterRead = { host.scope = 1 }
                assertThrows(IllegalStateException::class.java) { ApplicationPackageTargetRuntime.resolve(plan, host, token()) }
                assertEquals(1, data.directoryReads)
            }
        }
    }

    @Test fun changedMembershipDoesNotReuseAConditionBooleanFromTheSameNativeSampleBucket() {
        for(provider in setOf(ApplicationCapabilities.RUNNING, ApplicationCapabilities.FOREGROUND)) {
            val data = Data()
            Host(LocalRuntimeHost(null, ShellExecutor("/bin/sh")), data).use { host ->
                val reads = AtomicInteger()
                val controller = SystemControlController(SystemControlBackend { _, _ -> object : SystemControlBinding {
                    override fun sampleKey(plan: SystemControlPlan) = ApplicationCapabilities.sampleKey(plan)
                    override fun execute(plan: SystemControlPlan, token: RunToken): Any = error("condition only")
                    override fun read(plan: SystemControlPlan, token: RunToken): Any {
                        reads.incrementAndGet()
                        return ApplicationMatching.match(plan) { it == "set.first" }
                    }
                    override fun matches(plan: SystemControlPlan, value: Any) = value as Boolean
                } }, { 0 })
                val prepared = controller.prepareNode(node(provider), host)
                val token = token().apply { nativeCondition = true }
                try {
                    assertEquals(true, result(prepared.execute(emptyMap(), token)))
                    assertEquals(true, result(prepared.execute(emptyMap(), token)))
                    assertEquals(1, reads.get())
                    data.settings = ApplicationSetCapabilities.remove(data.settings, "work", setOf("set.first"))
                    assertEquals(false, result(prepared.execute(emptyMap(), token)))
                    assertEquals(2, reads.get())
                } finally { prepared.close(); controller.close(); assertTrue(controller.awaitClosed(3000)) }
            }
        }
    }

    @Test fun deletedSetsStayUnavailableUnderConditionInversionInTheRealEngine() {
        for(provider in ApplicationPackageTargets.providers.intersect(SystemControls.conditions)) {
            val data = Data().apply { settings = ApplicationSetsSettings() }
            Host(LocalRuntimeHost(null, ShellExecutor("/bin/sh")), data).use { host ->
                val calls = AtomicInteger()
                val controller = SystemControlController(SystemControlBackend { _, _ -> error("No platform binding for a deleted target") }, { 0 })
                val ended = CompletableFuture<ExecutionRecord>()
                val engine = RuleEngine("deleted-application-target", host = host,
                    changed = { if(it.status != RunStatus.RUNNING) ended.complete(it) }, configureHandlers = { handlers ->
                        SystemControlRuntime.register(handlers, host, controller)
                        handlers.register("fixture.after-condition", ActionHandler { _, _, _ -> calls.incrementAndGet() }, ConditionHandler { false })
                    })
                try {
                    val rule = RuleDefinition(hook = null, conditions = listOf(node(provider).copy(invert = true)),
                        actions = listOf(ScriptNode(provider = "fixture.after-condition")))
                    engine.prepareRule(rule); engine.run(rule)
                    val record = ended.get(10, TimeUnit.SECONDS)
                    assertEquals(provider, RunStatus.UNAVAILABLE, record.status)
                    assertTrue(record.error.orEmpty().contains("应用集不存在"))
                    assertEquals(0, calls.get())
                } finally { engine.close(); assertTrue(engine.awaitClosed(3000)); controller.close(); assertTrue(controller.awaitClosed(3000)) }
            }
        }
    }
    @Test fun scopedComponentAndProcessPlansKeepTypedIntentAndReleaseAllUserBindings() {
        val owner = ApplicationProfileKey("a".repeat(32), 0)
        val foreign = ApplicationProfileKey(owner.directory, 42)
        val inputs = listOf(
            ApplicationServices.START_ACTIVITY to "component",
            ApplicationServices.START_SERVICE to "component",
            ApplicationServices.STOP_SERVICE to "components",
            ApplicationServices.SERVICE_RUNNING to "components",
            ApplicationServices.ACTIVITY_VISIBLE to "components",
            ApplicationServices.KILL to "processes",
            ApplicationActions.FINISH_ACTIVITY to "packageName",
        )
        for ((provider, key) in inputs) {
            val name = when (key) {
                "processes" -> "com.test.app:worker"
                "packageName" -> "com.test.app"
                else -> "com.test.app/com.test.app.Worker"
            }
            val multiple = key == "components" || key == "processes"
            var allowed = true
            val data = object : Data() {
                override fun scopedApplicationReferences(selected: Int, references: List<ApplicationReference>, provider: String,
                    ownerOnly: Boolean, checkActive: () -> Unit): ScopedApplicationTargets {
                    assertEquals(0, selected)
                    val groups = references.groupBy({ when (it.profile) { null, owner -> 0; foreign -> 10; else -> error("unknown profile") } }, { it.name })
                    return ScopedApplicationTargets(selected, groups, { checkActive(); require(allowed) { "profile revoked" } })
                }
            }
            val seen = mutableListOf<Pair<Int, SystemControlPlan>>()
            val closed = AtomicInteger()
            val bound = AtomicInteger()
            Host(LocalRuntimeHost(null, ShellExecutor("/bin/sh")), data).use { host ->
                val controller = SystemControlController(SystemControlBackend { _, user -> bound.incrementAndGet(); object : SystemControlBinding {
                    override fun execute(plan: SystemControlPlan, token: RunToken): Any { seen += user to plan; return true }
                    override fun read(plan: SystemControlPlan, token: RunToken): Any = execute(plan, token)
                    override fun matches(plan: SystemControlPlan, value: Any) = value as Boolean
                    override fun close() { closed.incrementAndGet() }
                } }, { 0 })
                var input = ScriptNode(provider = provider, configuration = mapOf(
                    key to JsonPrimitive(if (multiple) "$name\n${foreign.qualify(name)}" else foreign.qualify(name))))
                if (provider == ApplicationActions.FINISH_ACTIVITY) input = input.copy(
                    configuration = input.configuration + ("activityClass" to JsonPrimitive(".Worker")))
                if (provider in ApplicationServices.intentActions) {
                    input = ApplicationServices.withExtras(input.copy(configuration = input.configuration + mapOf(
                        "action" to JsonPrimitive("test.START"), "data" to JsonPrimitive("content://fixture/item"),
                        "mime" to JsonPrimitive("text/plain"), "categories" to JsonPrimitive("test.CATEGORY"), "flags" to JsonPrimitive("0x10000000"))),
                        IntentExtras(listOf(IntentExtra(key = "count", type = IntentExtraType.INT, value = "7"))))
                }
                val prepared = controller.prepareNode(input, host)
                try {
                    result(prepared.execute(emptyMap(), token()))
                    assertEquals(if (multiple) listOf(0, 10) else listOf(10), seen.map { it.first })
                    seen.forEach { (_, plan) ->
                        assertEquals(name, plan.text(key))
                        if (provider in ApplicationServices.intentActions) {
                            val intent = plan.content as ApplicationIntent
                            assertNull(intent.component!!.profile)
                            assertEquals(name, intent.component!!.flattened)
                            assertEquals("test.START", intent.action)
                            assertEquals("content://fixture/item", intent.data)
                            assertEquals("text/plain", intent.mime)
                            assertEquals(listOf("test.CATEGORY"), intent.categories)
                            assertEquals(0x10000000, intent.flags)
                            assertEquals(7, intent.extras["count"])
                        }
                    }
                    assertEquals(0, data.directoryReads)
                    val effects = seen.size
                    allowed = false
                    assertThrows(Exception::class.java) { result(prepared.execute(emptyMap(), token())) }
                    assertEquals("revocation must stop before any user effect", effects, seen.size)
                } finally { prepared.close(); controller.close(); assertTrue(controller.awaitClosed(3000)) }
                assertEquals(bound.get(), closed.get())
            }
        }
    }

    @Test fun deviceAppControlTargetsPreserveUsersAndRevalidateBeforeAnyEffect() {
        val foreign = ApplicationProfileKey("a".repeat(32), 42)
        val packageName = "com.test.app"
        for (provider in DeviceAppControls.batchActions + DeviceAppControls.packageConditions) {
            val batch = provider in DeviceAppControls.batchActions
            val key = requireNotNull(DeviceAppControls.targetField(provider, false))
            var allowed = true
            val data = object : Data() {
                override fun scopedApplicationReferences(selected: Int, references: List<ApplicationReference>, provider: String,
                    ownerOnly: Boolean, checkActive: () -> Unit): ScopedApplicationTargets {
                    assertFalse(ownerOnly)
                    val groups = references.groupBy({ if (it.profile == foreign) 10 else 0 }, { it.name })
                    return ScopedApplicationTargets(selected, groups, {
                        checkActive()
                        if (!allowed) throw CapabilityUnavailable("profile revoked")
                    })
                }
            }
            val seen = mutableListOf<Pair<Int, String>>()
            val bound = AtomicInteger()
            val closed = AtomicInteger()
            Host(LocalRuntimeHost(null, ShellExecutor("/bin/sh")), data).use { host ->
                val controller = SystemControlController(SystemControlBackend { _, user ->
                    bound.incrementAndGet()
                    object : SystemControlBinding {
                        override fun execute(plan: SystemControlPlan, token: RunToken): Any {
                            seen += user to plan.text(key)
                            return ApplicationActionResults.finish(user,
                                listOf(mapOf("packageName" to plan.text(key), "status" to "COMPLETED")))
                        }
                        override fun read(plan: SystemControlPlan, token: RunToken): Any {
                            seen += user to plan.text(key)
                            return true
                        }
                        override fun matches(plan: SystemControlPlan, value: Any) = plan.state(value as Boolean)
                        override fun close() { closed.incrementAndGet() }
                    }
                }, { 0 })
                val target = if (batch) "$packageName\n${foreign.qualify(packageName)}" else foreign.qualify(packageName)
                val prepared = controller.prepareNode(ScriptNode(provider = provider,
                    configuration = mapOf(key to JsonPrimitive(target))), host)
                try {
                    val output = result(prepared.execute(emptyMap(), token()))
                    assertEquals(if (batch) listOf(0 to packageName, 10 to packageName) else listOf(10 to packageName), seen)
                    if (batch) {
                        val rows = (output as Map<*, *>)["items"] as List<*>
                        assertEquals(listOf(0, 10), rows.map { (it as Map<*, *>)["userId"] })
                    } else assertEquals(true, output)
                    val effects = seen.size
                    allowed = false
                    assertThrows(Exception::class.java) { result(prepared.execute(emptyMap(), token())) }
                    assertEquals("all targets must be checked before the first effect", effects, seen.size)
                    assertEquals(0, data.directoryReads)
                } finally { prepared.close(); controller.close(); assertTrue(controller.awaitClosed(3000)) }
                assertEquals(bound.get(), closed.get())
            }
        }
    }

    @Test fun allRecentTasksOnlyUsesOwnerExclusionsAndStillValidatesForeignReferences() {
        val foreign = ApplicationProfileKey("a".repeat(32), 42)
        for (includeOwner in listOf(false, true)) {
            var allowed = true
            val data = object : Data() {
                override fun scopedApplicationReferences(selected: Int, references: List<ApplicationReference>, provider: String,
                    ownerOnly: Boolean, checkActive: () -> Unit): ScopedApplicationTargets {
                    assertTrue(ownerOnly)
                    assertEquals(DeviceAppControls.REMOVE_TASKS, provider)
                    val groups = references.groupBy({ if (it.profile == foreign) 10 else 0 }, { it.name })
                    return ScopedApplicationTargets(selected, groups, {
                        checkActive()
                        if (!allowed) throw CapabilityUnavailable("excluded profile revoked")
                    })
                }
            }
            val boundUsers = mutableListOf<Int>()
            val exclusions = mutableListOf<String>()
            val closed = AtomicInteger()
            Host(LocalRuntimeHost(null, ShellExecutor("/bin/sh")), data).use { host ->
                val controller = SystemControlController(SystemControlBackend { _, user ->
                    boundUsers += user
                    object : SystemControlBinding {
                        override fun execute(plan: SystemControlPlan, token: RunToken): Any {
                            assertEquals("ALL", plan.text("scope"))
                            exclusions += plan.text("excludedPackages")
                            return ApplicationActionResults.finish(user, emptyList())
                        }
                        override fun read(plan: SystemControlPlan, token: RunToken): Any =
                            error("Recent-task action reached condition reader")
                        override fun matches(plan: SystemControlPlan, value: Any): Boolean =
                            error("Recent-task action reached condition matcher")
                        override fun close() { closed.incrementAndGet() }
                    }
                }, { 0 })
                val excluded = (if (includeOwner) "com.test.app\n" else "") + foreign.qualify("com.test.app")
                val prepared = controller.prepareNode(ScriptNode(provider = DeviceAppControls.REMOVE_TASKS,
                    configuration = mapOf("scope" to JsonPrimitive("ALL"), "excludedPackages" to JsonPrimitive(excluded))), host)
                try {
                    result(prepared.execute(emptyMap(), token()))
                    assertEquals(listOf(if (includeOwner) "com.test.app" else ""), exclusions)
                    assertEquals(listOf(0), boundUsers)
                    allowed = false
                    assertThrows(Exception::class.java) { result(prepared.execute(emptyMap(), token())) }
                    assertEquals(1, exclusions.size)
                } finally { prepared.close(); controller.close(); assertTrue(controller.awaitClosed(3000)) }
                assertEquals(boundUsers.size, closed.get())
            }
        }
    }

    @Test fun unavailableProfileCannotSatisfyInvertedDeviceAppConditions() {
        val foreign = ApplicationProfileKey("a".repeat(32), 42)
        for (provider in DeviceAppControls.packageConditions) {
            val data = object : Data() {
                override fun scopedApplicationReferences(selected: Int, references: List<ApplicationReference>, provider: String,
                    ownerOnly: Boolean, checkActive: () -> Unit): ScopedApplicationTargets =
                    throw CapabilityUnavailable("profile revoked")
            }
            Host(LocalRuntimeHost(null, ShellExecutor("/bin/sh")), data).use { host ->
                val controller = SystemControlController(SystemControlBackend { _, _ -> error("No binding for a revoked profile") }, { 0 })
                val calls = AtomicInteger()
                val ended = CompletableFuture<ExecutionRecord>()
                val engine = RuleEngine("revoked-profile-condition", host = host,
                    changed = { if (it.status != RunStatus.RUNNING) ended.complete(it) }, configureHandlers = { handlers ->
                        SystemControlRuntime.register(handlers, host, controller)
                        handlers.register("fixture.after-condition", ActionHandler { _, _, _ -> calls.incrementAndGet() }, ConditionHandler { false })
                    })
                try {
                    val condition = ScriptNode(provider = provider, invert = true,
                        configuration = mapOf("packageName" to JsonPrimitive(foreign.qualify("com.test.app"))))
                    val rule = RuleDefinition(hook = null, conditions = listOf(condition),
                        actions = listOf(ScriptNode(provider = "fixture.after-condition")))
                    engine.prepareRule(rule); engine.run(rule)
                    assertEquals(provider, RunStatus.UNAVAILABLE, ended.get(10, TimeUnit.SECONDS).status)
                    assertEquals(0, calls.get())
                } finally { engine.close(); assertTrue(engine.awaitClosed(3000)); controller.close(); assertTrue(controller.awaitClosed(3000)) }
            }
        }
    }

}
