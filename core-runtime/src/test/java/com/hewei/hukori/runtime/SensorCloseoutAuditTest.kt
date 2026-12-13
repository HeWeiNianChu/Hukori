package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SensorCloseoutAuditTest {
    private open class Access : SensorAccess {
        var alive = true
        var uid = 1012345
        var missing = false
        var readFailure = false
        var afterWrite: () -> Unit = {}
        val writes = AtomicInteger()
        val reads = AtomicInteger()
        val lookups = AtomicInteger()
        val closes = AtomicInteger()
        val privacy = mutableMapOf<Pair<SensorCapabilities.Sensor, Int>, Boolean>()
        val overrides = mutableMapOf<Int, Boolean>()
        override val valid get() = alive
        override fun privacy(sensor: SensorCapabilities.Sensor, user: Int): Boolean {
            reads.incrementAndGet(); if (readFailure) throw CapabilityUnavailable("read failed")
            return privacy[sensor to user] ?: false
        }
        override fun setPrivacy(sensor: SensorCapabilities.Sensor, user: Int, enabled: Boolean) {
            writes.incrementAndGet(); privacy[sensor to user] = enabled; afterWrite()
        }
        override fun applicationUid(packageName: String, user: Int): Int {
            lookups.incrementAndGet(); if (missing) throw CapabilityUnavailable("package absent")
            return uid
        }
        override fun uidActive(uid: Int): Boolean {
            reads.incrementAndGet(); if (readFailure) throw CapabilityUnavailable("read failed")
            return overrides[uid] ?: true
        }
        override fun overrideUid(uid: Int, active: Boolean?) {
            writes.incrementAndGet(); if (active == null) overrides.remove(uid) else overrides[uid] = active; afterWrite()
        }
        override fun close() { closes.incrementAndGet() }
    }
    private fun node(sensor: SensorCapabilities.Sensor, mode: String, vararg fields: Pair<String, String>) = ScriptNode(
        provider = "system.sensor.${sensor.key}.$mode",
        configuration = (if (sensor == SensorCapabilities.Sensor.APP) mapOf("packageName" to "com.hewei.hukori.fixture") else emptyMap())
            .plus(fields).mapValues { JsonPrimitive(it.value) })
    private fun value(value: Any?): Any? = if (value is PendingAction) value.future.get(5, TimeUnit.SECONDS) else value

    @Test fun sharedUidAndReinstalledPackageAreResolvedForEveryExecution() {
        val access = Access(); val binding = SensorControlBinding(access, 10); val sensor = SensorCapabilities.Sensor.APP
        binding.execute(SensorCapabilities.parse(node(sensor, "control")), RunToken())
        val sibling = binding.execute(SensorCapabilities.parse(node(sensor, "read", "packageName" to "com.hewei.hukori.sibling")), RunToken()) as Map<*, *>
        assertEquals("IDLE", sibling["state"]); assertEquals(1012345, sibling["uid"])
        access.uid = 1012346
        val reinstalled = binding.execute(SensorCapabilities.parse(node(sensor, "read")), RunToken()) as Map<*, *>
        assertEquals("ACTIVE", reinstalled["state"]); assertEquals(1012346, reinstalled["uid"])
        assertEquals(3, access.lookups.get()); assertEquals(mapOf(1012345 to false), access.overrides)
        access.missing = true
        assertThrows(CapabilityUnavailable::class.java) { binding.execute(SensorCapabilities.parse(node(sensor, "control")), RunToken()) }
        assertEquals(1, access.writes.get())
    }

    @Test fun postWriteReadFailureIsUnknownAndNeverReplayedForAnySensor() {
        SensorCapabilities.Sensor.entries.forEach { sensor ->
            val access = Access(); val binding = SensorControlBinding(access, 10)
            access.afterWrite = { access.readFailure = true }
            val error = assertThrows(CapabilityUnavailable::class.java) {
                binding.execute(SensorCapabilities.parse(node(sensor, "control")), RunToken())
            }
            assertTrue(error.message.orEmpty().contains("结果未知"))
            assertEquals(1, access.writes.get()); assertEquals(1, access.reads.get())
            val match = SensorCapabilities.parse(node(sensor, "match"))
            assertThrows(CapabilityUnavailable::class.java) { binding.read(match, RunToken()) }
            assertEquals(1, access.writes.get())
        }
    }

    @Test fun cancellationAfterSubmissionDoesNotReadBackRetryOrRestoreAnySensor() {
        SensorCapabilities.Sensor.entries.forEach { sensor ->
            val access = Access(); val token = RunToken(); val binding = SensorControlBinding(access, 10)
            access.afterWrite = { token.cancelled = true }
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                binding.execute(SensorCapabilities.parse(node(sensor, "control")), token)
            }
            binding.close()
            assertEquals(1, access.writes.get()); assertEquals(0, access.reads.get()); assertEquals(1, access.closes.get())
            if (sensor == SensorCapabilities.Sensor.APP) assertEquals(false, access.overrides[1012345])
            else assertEquals(true, access.privacy[sensor to 10])
        }
    }

    @Test fun readAndMatchPrepareWithoutWritingAndFailuresStopBeforeSubmission() {
        SensorCapabilities.Sensor.entries.forEach { sensor ->
            val preparations = mutableListOf<Boolean>()
            val access = object : Access() {
                override fun prepare(sensor: SensorCapabilities.Sensor, user: Int, writing: Boolean) {
                    preparations += writing
                    if (writing) throw CapabilityUnavailable("setter missing")
                }
            }
            val binding = SensorControlBinding(access, 10)
            binding.execute(SensorCapabilities.parse(node(sensor, "read")), RunToken())
            val plan = SensorCapabilities.parse(node(sensor, "match"))
            assertFalse(binding.matches(plan, binding.read(plan, RunToken())))
            assertThrows(CapabilityUnavailable::class.java) { binding.execute(SensorCapabilities.parse(node(sensor, "control")), RunToken()) }
            assertEquals(listOf(false, false, true), preparations); assertEquals(0, access.writes.get())
        }
    }

    @Test fun conditionSnapshotIsPerBatchAndInvalidBindingsAreReplaced() {
        SensorCapabilities.Sensor.entries.forEach { sensor ->
            val first = Access(); val second = Access(); val binds = AtomicInteger()
            val controller = SystemControlController(SystemControlBackend { _, user ->
                SensorControlBinding(if (binds.getAndIncrement() == 0) first else second, user)
            }, { 10 })
            val initial = if (sensor == SensorCapabilities.Sensor.APP) "ACTIVE" else "OFF"
            val changed = if (sensor == SensorCapabilities.Sensor.APP) "IDLE" else "ON"
            val before = controller.prepare(SensorCapabilities.parse(node(sensor, "match", "state" to initial)))
            val after = controller.prepare(SensorCapabilities.parse(node(sensor, "match", "state" to changed)))
            try {
                val batch = RunToken().also { it.nativeCondition = true }
                assertEquals(true, value(before.execute(emptyMap(), batch)))
                if (sensor == SensorCapabilities.Sensor.APP) first.overrides[first.uid] = false else first.privacy[sensor to 10] = true
                assertEquals(false, value(after.execute(emptyMap(), batch))); assertEquals(1, first.reads.get())
                assertEquals(true, value(after.execute(emptyMap(), RunToken().also { it.nativeCondition = true })))
                first.alive = false
                assertEquals(true, value(before.execute(emptyMap(), RunToken())))
                assertEquals(2, binds.get()); assertEquals(1, first.closes.get())
            } finally { before.close(); after.close(); controller.close(); assertTrue(controller.awaitClosed(5000)) }
            assertEquals(1, second.closes.get())
        }
    }

    @Test fun everyActionUsesProductionRegistrationAndEngineOutputNaming() {
        for (sensor in SensorCapabilities.Sensor.entries) for (mode in listOf("control", "read")) for (key in listOf("", "chosen")) {
            val access = Access(); val controller = SystemControlController(SystemControlBackend { _, user -> SensorControlBinding(access, user) }, { 10 })
            val host = LocalRuntimeHost(null, ShellExecutor()); val done = CountDownLatch(1)
            var record: ExecutionRecord? = null
            try {
                RuleEngine("sensor-closeout-audit", host = host, configureHandlers = { handlers ->
                    SystemControlRuntime.register(handlers, host, controller)
                    handlers.register("test.sensor.audit.consume", ActionHandler { _, bindings, _ ->
                        val output = bindings[key.ifBlank { "sensorResult" }] as Map<*, *>
                        assertEquals(sensor.key, output["sensor"])
                        assertEquals(if (mode == "control") "CONFIRMED" else "READ", output["status"])
                        assertFalse(bindings.containsKey(if (key.isBlank()) "chosen" else "sensorResult"))
                        true
                    }, ConditionHandler { it as Boolean })
                }, changed = { if (it.status != RunStatus.RUNNING) { record = it; done.countDown() } }).use { engine ->
                    val rule = RuleDefinition(hook = null, actions = listOf(node(sensor, mode).copy(outputKey = key), ScriptNode(provider = "test.sensor.audit.consume")))
                    engine.prepareRule(rule); engine.run(rule); assertTrue(done.await(10, TimeUnit.SECONDS))
                }
                assertEquals(record?.error, RunStatus.SUCCESS, record?.status)
            } finally { controller.close(); assertTrue(controller.awaitClosed(5000)); host.close() }
            assertEquals(1, access.closes.get())
        }
    }
}
