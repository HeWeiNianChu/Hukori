package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.*

class ConnectivityRuntimeTest {
    private class Scheduler : ConnectivityScheduler {
        val work = ConnectivityLane.entries.associateWith { ArrayDeque<() -> Unit>() }
        val timers = linkedSetOf<() -> Unit>()
        var enqueues = 0
        override fun execute(lane: ConnectivityLane, block: () -> Unit): AutoCloseable { enqueues++; work.getValue(lane) += block; return AutoCloseable { work.getValue(lane).remove(block) } }
        override fun after(delayMillis: Long, block: () -> Unit): AutoCloseable { timers += block; return AutoCloseable { timers -= block } }
        fun drain(lane: ConnectivityLane? = null) {
            var limit = 2000
            while((if(lane == null) work.values else listOf(work.getValue(lane))).any { it.isNotEmpty() }) {
                check(--limit > 0)
                (if(lane == null) work.values else listOf(work.getValue(lane))).forEach { if(it.isNotEmpty()) it.removeFirst()() }
            }
        }
        fun expire() { timers.toList().forEach { it() }; drain() }
    }
    private class Device {
        var value: ConnectivitySnapshot? = ConnectivitySnapshot.Switch(false)
        val writes = mutableListOf<Boolean>()
        var binds = 0; var reads = 0; var registrations = 0; var closes = 0; var readCloses = 0; var writePreparations = 0
        var failure: Throwable? = null
        var onWrite: (() -> Unit)? = null
        var onStart: (() -> Unit)? = null
        var onBind: (() -> Unit)? = null
        var onPrepareWrite: (() -> Unit)? = null
        var onStopRead: (() -> Unit)? = null
        var onReleaseWrite: (() -> Unit)? = null
        var closeFailure = false
        var invalidate: ((Throwable) -> Unit)? = null
        val listeners = LinkedHashSet<(ConnectivitySnapshot) -> Unit>()
        fun event(value: ConnectivitySnapshot) { this.value = value; listeners.toList().forEach { it(value) } }
        fun bind(key: String, invalidated: (Throwable) -> Unit): ConnectivityBinding {
            binds++; onBind?.invoke(); invalidate = invalidated
            return object : ConnectivityBinding {
                override val key = key
                private var listener: ((ConnectivitySnapshot) -> Unit)? = null
                override fun start(publish: (ConnectivitySnapshot) -> Unit) {
                    registrations++; reads++; listener = publish; listeners += publish; onStart?.invoke(); value?.let(publish)
                }
                override fun prepareWrite() { writePreparations++; onPrepareWrite?.invoke() }
                override fun releaseWrite() { onReleaseWrite?.invoke() }
                override fun stopRead() { readCloses++; listener?.let { listeners -= it }; listener = null; onStopRead?.invoke() }
                override fun write(enabled: Boolean) { onWrite?.invoke(); failure?.let { throw it }; writes += enabled }
                override fun close() { closes++; listener?.let { listeners -= it }; if(closeFailure) error("unregister failed") }
            }
        }
    }
    private class Fixture : AutoCloseable {
        val device = Device(); val scheduler = Scheduler(); var user = 0
        val sources = ConnectivitySources(ConnectivityBackend { plan, user, invalidated -> device.bind("$user:${plan.sampleKey}", invalidated) }, scheduler)
        val controller = ConnectivityController(sources, scheduler, { user })
        override fun close() { controller.close(); scheduler.drain() }
    }
    private fun plan(kind: ConnectivitySwitch, operation: ConnectivityOperation? = ConnectivityOperation.ENABLE) =
        ConnectivityPlan(if(operation == null) ConnectivityCapabilities.match(kind) else ConnectivityCapabilities.control(kind), kind, operation)
    private fun failure(result: PendingAction): Throwable = try { result.future.join(); error("expected failure") }
        catch(e: CompletionException) { e.cause!! } catch(e: CancellationException) { e }
    private fun run(f: Fixture, p: ConnectivityController.Prepared, token: RunToken = RunToken()): Any? {
        val value = f.controller.execute(p, token); f.scheduler.drain(); return if(value is PendingAction) value.future.join() else value
    }

    @Test fun allSevenExplicitControlsCompleteAtSubmitWithoutReadingOrObserving() {
        ConnectivitySwitch.entries.forEach { kind -> Fixture().use { f ->
            for(operation in listOf(ConnectivityOperation.ENABLE, ConnectivityOperation.DISABLE)) f.controller.prepare(plan(kind, operation)).use { prepared ->
                val result = run(f, prepared)
                assertEquals("已提交${if(operation == ConnectivityOperation.ENABLE) "开启" else "关闭"}${kind.label}请求", result)
                assertEquals(0, f.device.reads); assertEquals(0, f.device.registrations)
            }
            assertEquals(listOf(true, false), f.device.writes)
        } }
    }
    @Test fun allSevenTogglesFollowPendingTargetsButConditionsStayActual() {
        ConnectivitySwitch.entries.forEach { kind -> Fixture().use { f ->
            f.controller.prepare(plan(kind, ConnectivityOperation.TOGGLE)).use { toggle ->
                f.controller.prepare(plan(kind, null)).use { condition ->
                    f.scheduler.drain()
                    run(f, toggle); run(f, toggle)
                    assertEquals(listOf(true, false), f.device.writes)
                    assertEquals(false, f.controller.execute(condition, RunToken()))
                    assertEquals(1, f.device.binds); assertEquals(1, f.device.reads); assertEquals(1, f.device.registrations)
                    f.device.event(ConnectivitySnapshot.Switch(true))
                    assertEquals(true, f.controller.execute(condition, RunToken()))
                }
            }
        } }
    }
    @Test fun rejectionPreservesTargetUnknownSubmissionClearsItAndNeverRetries() {
        Fixture().use { f -> f.controller.prepare(plan(ConnectivitySwitch.TORCH, ConnectivityOperation.TOGGLE)).use { p ->
            run(f, p); f.device.failure = ConnectivityRequestRejected("no")
            val rejected = f.controller.execute(p, RunToken()) as PendingAction; f.scheduler.drain(); assertTrue(failure(rejected) is ConnectivityRequestRejected)
            f.device.failure = null; run(f, p); assertEquals(listOf(true, false), f.device.writes)
            f.device.failure = IllegalStateException("reply lost")
            val unknown = f.controller.execute(p, RunToken()) as PendingAction; f.scheduler.drain(); assertTrue(failure(unknown).message!!.contains("可能已提交"))
            f.device.failure = null; run(f, p); assertEquals(listOf(true, false, true), f.device.writes)
        } }
    }
    @Test fun allElevenWarmConditionsHaveZeroQueriesRegistrationsOrEnqueues() {
        ConnectivityCapabilities.conditions.forEach { id -> Fixture().use { f ->
            f.device.value = when(id) {
                in ConnectivityCapabilities.connections -> ConnectivitySnapshot.Peers(listOf(ConnectivitySnapshot.Peer("office", "AA:BB:CC:DD:EE:FF")))
                in ConnectivityCapabilities.networks -> ConnectivitySnapshot.Network(true, true, setOf(DefaultNetworkType.WIFI))
                else -> ConnectivitySnapshot.Switch(true)
            }
            f.controller.prepare(ConnectivityCapabilities.parse(ScriptNode(provider = id))).use { p ->
                f.scheduler.drain()
                val counters = listOf(f.device.reads, f.device.registrations, f.scheduler.enqueues, f.scheduler.timers.size)
                repeat(1000) { assertEquals(id, true, f.controller.execute(p, RunToken())) }
                assertEquals(counters, listOf(f.device.reads, f.device.registrations, f.scheduler.enqueues, f.scheduler.timers.size))
                assertEquals(0, f.controller.pendingCount)
            }
        } }
    }
    @Test fun repeatedTorchActionsReuseSelectionBindingAndStateSubscription() {
        Fixture().use { f -> f.controller.prepare(plan(ConnectivitySwitch.TORCH, ConnectivityOperation.TOGGLE)).use { p ->
            repeat(200) { run(f, p) }
            assertEquals(1, f.device.binds); assertEquals(1, f.device.reads); assertEquals(1, f.device.registrations)
            assertEquals(200, f.device.writes.size); assertEquals(1, f.scheduler.timers.size)
        }; f.scheduler.drain(); assertEquals(1, f.device.closes); assertTrue(f.device.listeners.isEmpty()) }
    }
    @Test fun preparingExplicitControlDoesNotReadButLaterConditionUpgradesSharedSource() {
        Fixture().use { f -> f.controller.prepare(plan(ConnectivitySwitch.WIFI)).use { action ->
            run(f, action); assertEquals(0, f.device.reads)
            f.controller.prepare(plan(ConnectivitySwitch.WIFI, null)).use { condition ->
                f.scheduler.drain(); assertEquals(false, f.controller.execute(condition, RunToken())); assertEquals(1, f.device.binds)
            }
            run(f, action); assertEquals(1, f.device.reads)
        } }
    }
    @Test fun initializationWaitIsEventDrivenTimeoutAndLateCallbackDoNotResurrectTask() {
        Fixture().use { f -> f.device.value = null
            f.controller.prepare(plan(ConnectivitySwitch.TORCH, null)).use { p ->
                val pending = f.controller.execute(p, RunToken()) as PendingAction; f.scheduler.drain()
                assertFalse(pending.future.isDone); assertEquals(1, f.device.reads)
                f.scheduler.expire(); assertTrue(failure(pending) is DeadlineExceeded)
                f.device.event(ConnectivitySnapshot.Switch(true)); f.scheduler.drain()
                assertEquals(0, f.controller.pendingCount); assertEquals(1, f.device.reads)
            }
        }
    }
    @Test fun queuedCancellationPreventsWriteAndReleasesExecutionLease() {
        Fixture().use { f -> val p = f.controller.prepare(plan(ConnectivitySwitch.WIFI)); val token = RunToken()
            val pending = f.controller.execute(p, token) as PendingAction
            token.cancelled = true; p.close(); f.scheduler.drain()
            assertTrue(failure(pending) is CancellationException); assertTrue(f.device.writes.isEmpty()); assertEquals(0, f.sources.sourceCount)
        }
    }
    @Test fun partialRegistrationFailureClosesReaderAndNextExecutionRetriesOnlyReader() {
        Fixture().use { f -> f.device.onStart = { throw IllegalStateException("registration") }
            f.controller.prepare(plan(ConnectivitySwitch.TORCH, null)).use { p ->
                val first = f.controller.execute(p, RunToken()) as PendingAction; f.scheduler.drain(); assertTrue(failure(first).message!!.contains("registration"))
                f.device.onStart = null
                assertEquals(false, run(f, p)); assertEquals(1, f.device.binds); assertEquals(1, f.device.readCloses)
            }; f.scheduler.drain(); assertEquals(1, f.device.closes)
        }
    }
    @Test fun deathAndUserSwitchInvalidateOldCallbacksAndBindings() {
        Fixture().use { f -> f.controller.prepare(plan(ConnectivitySwitch.TORCH, null)).use { p ->
            f.scheduler.drain(); val old = f.device.listeners.single()
            f.device.invalidate!!(CapabilityUnavailable("dead")); f.device.value = ConnectivitySnapshot.Switch(true)
            assertEquals(true, run(f, p)); old(ConnectivitySnapshot.Switch(false)); assertEquals(true, run(f, p))
            f.user = 10; f.controller.reset(); assertEquals(true, run(f, p, RunToken().apply { executionScope = 10 }))
            assertEquals(3, f.device.binds)
            assertThrows(CancellationException::class.java) { f.controller.execute(p, RunToken().apply { executionScope = 0 }) }
        } }
    }
    @Test fun uncertainUnavailableAndTransitionNeverBecomeFalse() {
        Fixture().use { f -> f.controller.prepare(plan(ConnectivitySwitch.TORCH, null)).use { p ->
            f.scheduler.drain()
            for(value in listOf(ConnectivitySnapshot.Switch(null), ConnectivitySnapshot.Unavailable("camera busy"))) {
                f.device.event(value); assertThrows(CapabilityUnavailable::class.java) { f.controller.execute(p, RunToken()) }
            }
        } }
    }
    @Test fun blockedBluetoothDoesNotBlockOtherLanesCancellationOrResourceOwnership() {
        ConnectivityExecutors().use { scheduler ->
            val entered = CountDownLatch(1); val release = CountDownLatch(1); val closed = CountDownLatch(1)
            val writes = AtomicInteger()
            val sources = ConnectivitySources(ConnectivityBackend { p, _, _ -> object : ConnectivityBinding {
                override val key = p.sampleKey
                override fun start(publish: (ConnectivitySnapshot) -> Unit) { publish(ConnectivitySnapshot.Switch(false)) }
                override fun write(enabled: Boolean) {
                    if(p.switch == ConnectivitySwitch.BLUETOOTH) { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
                    writes.incrementAndGet()
                }
                override fun close() { if(p.switch == ConnectivitySwitch.BLUETOOTH) closed.countDown() }
            } }, scheduler)
            ConnectivityController(sources, scheduler, { 0 }).use { c ->
                val bt = c.prepare(plan(ConnectivitySwitch.BLUETOOTH)); val token = RunToken()
                val pending = c.execute(bt, token) as PendingAction
                try {
                    assertTrue(entered.await(3, TimeUnit.SECONDS)); token.cancelled = true; bt.close()
                    assertTrue(failure(pending) is CancellationException); assertEquals(1L, closed.count)
                    c.prepare(plan(ConnectivitySwitch.BLUETOOTH)).use { queued ->
                        repeat(1000) {
                            val cancellation = RunToken(); val wait = c.execute(queued, cancellation) as PendingAction
                            cancellation.cancelled = true; assertTrue(failure(wait) is CancellationException)
                        }
                    }
                    assertTrue(scheduler.queuedCount <= 2)
                    c.prepare(plan(ConnectivitySwitch.TORCH)).use { torch ->
                        assertTrue((c.execute(torch, RunToken()) as PendingAction).future.get(2, TimeUnit.SECONDS) is String)
                    }
                    val fired = CountDownLatch(1); scheduler.after(1) { fired.countDown() }; assertTrue(fired.await(1, TimeUnit.SECONDS))
                    assertEquals(1, c.pendingCount)
                } finally { release.countDown() }
                assertTrue(closed.await(3, TimeUnit.SECONDS))
            }
        }
    }
    @Test fun preparationLeaseAndExecutionLeaseHaveIndependentLifetimes() {
        Fixture().use { f -> val p = f.controller.prepare(plan(ConnectivitySwitch.TORCH))
            val pending = f.controller.execute(p, RunToken()) as PendingAction; p.close()
            assertEquals(0, f.device.closes); f.scheduler.drain(); assertTrue(pending.future.join() is String)
            assertEquals(1, f.device.closes)
        }
    }
    @Test fun runtimePrecompilesFixedFiltersAndSharesNativeNetworkSnapshot() {
        Fixture().use { f -> LocalRuntimeHost(null, ShellExecutor("/bin/sh")).use { host ->
            val handlers = CapabilityHandlers(); ConnectivityRuntime.register(handlers, host, f.controller)
            f.device.value = ConnectivitySnapshot.Network(true, true, setOf(DefaultNetworkType.WIFI))
            handlers.prepare(ScriptNode(provider = ConnectivityCapabilities.NETWORK_STATE))!!.use { state ->
                handlers.prepare(ScriptNode(provider = ConnectivityCapabilities.NETWORK_TYPE))!!.use { type ->
                    f.scheduler.drain(); val token = RunToken().apply { executionScope = 0; nativeCondition = true }
                    assertEquals(true, state.execute(emptyMap(), token))
                    f.device.event(ConnectivitySnapshot.Network(false, false, emptySet()))
                    assertEquals(true, type.execute(emptyMap(), token)); assertEquals(1, f.device.binds)
                }
            }
            f.device.value = ConnectivitySnapshot.Peers(listOf(ConnectivitySnapshot.Peer("office", null)))
            val node = ScriptNode(provider = ConnectivityCapabilities.WIFI_CONNECTION, configuration = mapOf("ssid" to JsonPrimitive("{networkName}")))
            handlers.prepare(node)!!.use { p -> f.scheduler.drain(); assertEquals(true, p.execute(mapOf("networkName" to "office"), RunToken().apply { executionScope = 0 })) }
        } }
    }
    @Test fun nativeFallbackCanClosePreparedImmediatelyWhilePendingStillOwnsSource() {
        Fixture().use { f -> LocalRuntimeHost(null, ShellExecutor("/bin/sh")).use { host ->
            val handlers = CapabilityHandlers(); ConnectivityRuntime.register(handlers, host, f.controller)
            val node = ScriptNode(provider = ConnectivityCapabilities.control(ConnectivitySwitch.TORCH))
            val pending = handlers.execute(node.provider, node, emptyMap(), RunToken().apply { executionScope = 0 }) as PendingAction
            f.scheduler.drain(); assertTrue(pending.future.join() is String); assertEquals(1, f.device.closes)
        } }
    }
    @Test fun rapidQueuedTogglesAreFifoAndExpiryDoesNotQuery() {
        Fixture().use { f -> f.controller.prepare(plan(ConnectivitySwitch.TORCH, ConnectivityOperation.TOGGLE)).use { p ->
            f.scheduler.drain()
            val pending = (0 until 20).map { f.controller.execute(p, RunToken()) as PendingAction }
            f.scheduler.drain(); pending.forEach { assertTrue(it.future.join() is String) }
            assertEquals((0 until 20).map { it % 2 == 0 }, f.device.writes)
            val reads = f.device.reads; f.scheduler.expire(); assertEquals(reads, f.device.reads)
            assertTrue(f.scheduler.timers.isEmpty()); run(f, p); assertEquals(true, f.device.writes.last())
        } }
    }
    @Test fun resetReleasesIdlePreparedSourcesAndLastOwnerCleanupHasNoTimersOrListeners() {
        Fixture().use { f ->
            val prepared = f.controller.prepare(plan(ConnectivitySwitch.TORCH, null)); f.scheduler.drain()
            assertEquals(1, f.device.listeners.size); f.controller.reset(); f.scheduler.drain()
            assertTrue(f.device.listeners.isEmpty()); assertEquals(1, f.device.closes)
            assertEquals(false, run(f, prepared)); prepared.close(); f.scheduler.drain()
            assertEquals(2, f.device.closes); assertEquals(0, f.sources.sourceCount)
            assertTrue(f.scheduler.timers.isEmpty())
        }
    }
    @Test fun pendingBudgetIsBoundedAndCancelledWaitersDoNotLeaveQueuedWork() {
        Fixture().use { f -> f.device.value = null
            f.controller.prepare(plan(ConnectivitySwitch.TORCH, null)).use { p ->
                val tokens = (0 until 32).map { RunToken() }
                tokens.forEach { f.controller.execute(p, it) }
                val rejected = f.controller.execute(p, RunToken()) as PendingAction
                assertTrue(failure(rejected) is CapabilityUnavailable)
                tokens.forEach { it.cancelled = true }; f.scheduler.drain()
                assertEquals(0, f.controller.pendingCount); assertTrue(f.scheduler.timers.isEmpty())
                assertTrue(f.scheduler.work.values.all { it.isEmpty() })
            }
        }
    }
    @Test fun failedUnregisterRetainsOwnerAndIsRetriedOnlyOnExplicitReset() {
        Fixture().use { f ->
            val p = f.controller.prepare(plan(ConnectivitySwitch.TORCH, null)); f.scheduler.drain()
            f.device.closeFailure = true; p.close(); f.scheduler.drain()
            assertEquals(1, f.sources.cleanupFailureCount); val attempts = f.device.closes
            f.scheduler.drain(); assertEquals(attempts, f.device.closes); assertTrue(f.device.listeners.isEmpty())
            f.device.closeFailure = false; f.controller.reset(); f.scheduler.drain()
            assertEquals(0, f.sources.cleanupFailureCount); assertEquals(attempts + 1, f.device.closes)
        }
    }
    @Test fun initialCallbackCannotPublishSuccessBeforeRegistrationHasCompleted() {
        ConnectivityExecutors().use { scheduler ->
            val entered = CountDownLatch(1); val release = CompletableFuture<Unit>(); val cleaned = CountDownLatch(1)
            val sources = ConnectivitySources(ConnectivityBackend { _, _, _ -> object : ConnectivityBinding {
                override val key = "initializing"
                override fun start(publish: (ConnectivitySnapshot) -> Unit) {
                    publish(ConnectivitySnapshot.Switch(true)); entered.countDown(); release.join()
                    error("partial registration failure")
                }
                override fun write(enabled: Boolean) = error("must not write")
                override fun stopRead() { cleaned.countDown() }
                override fun close() { cleaned.countDown() }
            } }, scheduler)
            ConnectivityController(sources, scheduler, { 0 }).use { c ->
                c.prepare(plan(ConnectivitySwitch.TORCH, null)).use { p ->
                    try {
                        assertTrue(entered.await(2, TimeUnit.SECONDS))
                        val result = c.execute(p, RunToken()); assertTrue(result is PendingAction)
                        release.complete(Unit)
                        assertTrue(failure(result as PendingAction).message!!.contains("partial registration"))
                        assertTrue(cleaned.await(2, TimeUnit.SECONDS))
                    } finally { release.complete(Unit) }
                }
            }
        }
    }
    @Test fun lastOwnerRetirementDiscardsDesiredTargetAndItsExpiry() {
        Fixture().use { f ->
            f.controller.prepare(plan(ConnectivitySwitch.TORCH, ConnectivityOperation.TOGGLE)).use { run(f, it) }
            f.scheduler.drain(); assertTrue(f.scheduler.timers.isEmpty()); assertTrue(f.device.listeners.isEmpty())
            // The hardware can change while there is no subscriber. A new source needs a fresh target.
            f.device.value = ConnectivitySnapshot.Switch(false)
            f.controller.prepare(plan(ConnectivitySwitch.TORCH, ConnectivityOperation.TOGGLE)).use { run(f, it) }
            assertEquals(listOf(true, true), f.device.writes)
        }
    }
    @Test fun earlierToggleEventDoesNotClearNewerOppositePendingTarget() {
        Fixture().use { f -> f.controller.prepare(plan(ConnectivitySwitch.TORCH, ConnectivityOperation.TOGGLE)).use { p ->
            run(f, p); run(f, p)
            f.device.event(ConnectivitySnapshot.Switch(true)) // delayed confirmation of the first request
            run(f, p)
            assertEquals(listOf(true, false, true), f.device.writes)
        } }
    }
    @Test fun readerFirstThenWriterUpgradesSameSourceAndWriterFailureCannotPoisonCondition() {
        Fixture().use { f ->
            f.controller.prepare(plan(ConnectivitySwitch.WIFI, null)).use { read ->
                f.scheduler.drain(); assertEquals(0, f.device.writePreparations)
                f.device.onPrepareWrite = { throw NoSuchMethodException("writer absent") }
                f.controller.prepare(plan(ConnectivitySwitch.WIFI)).use { write ->
                    f.scheduler.drain()
                    assertEquals(false, f.controller.execute(read, RunToken()))
                    val result = f.controller.execute(write, RunToken()) as PendingAction
                    f.scheduler.drain(); assertTrue(failure(result) is NoSuchMethodException)
                    assertEquals(1, f.device.binds); assertEquals(1, f.device.registrations)
                    f.device.onPrepareWrite = null
                    assertTrue(run(f, write) is String)
                    assertEquals(false, f.controller.execute(read, RunToken()))
                }
            }
        }
    }
    @Test fun failedReaderDoesNotBlockExplicitWriterAndLastReaderReleasesOnlyItsResources() {
        Fixture().use { f ->
            f.controller.prepare(plan(ConnectivitySwitch.LOCATION)).use { write ->
                assertTrue(run(f, write) is String)
                f.device.onStart = { throw IllegalStateException("read failed") }
                f.controller.prepare(plan(ConnectivitySwitch.LOCATION, null)).use { read ->
                    f.scheduler.drain()
                    assertTrue(run(f, write) is String)
                    val result = f.controller.execute(read, RunToken()) as PendingAction
                    f.scheduler.drain(); assertTrue(failure(result).message!!.contains("read failed"))
                    f.device.onStart = null; assertEquals(false, run(f, read))
                }
                f.scheduler.drain(); assertTrue(f.device.listeners.isEmpty())
                assertEquals(0, f.device.closes); assertTrue(run(f, write) is String)
            }
        }
    }
    @Test fun reacquireDuringReaderRemovalRestartsOnlyReaderAndDropsOldCallbacks() {
        Fixture().use { f ->
            val writer = f.sources.acquire(plan(ConnectivitySwitch.WIFI), 0)
            val reader = f.sources.acquire(plan(ConnectivitySwitch.WIFI, null), 0)
            f.scheduler.drain()
            val old = f.device.listeners.single()
            var replacement: ConnectivitySources.Lease? = null
            f.device.onStopRead = {
                f.device.onStopRead = null
                replacement = f.sources.acquire(plan(ConnectivitySwitch.WIFI, null), 0)
            }
            reader.close(); f.scheduler.drain()
            assertTrue(replacement!!.ready); assertTrue(writer.ready)
            assertEquals(1, f.device.binds); assertEquals(1, f.device.writePreparations)
            assertEquals(2, f.device.registrations)
            f.device.event(ConnectivitySnapshot.Switch(true))
            old(ConnectivitySnapshot.Switch(false))
            assertEquals(ConnectivitySnapshot.Switch(true), replacement!!.readSnapshot())
            replacement!!.close(); writer.close(); f.scheduler.drain()
            assertEquals(0, f.sources.sourceCount)
        }
    }
    @Test fun successfulRoleRecoveryClearsOnlyItsOwnCleanupFailure() {
        Fixture().use { f ->
            f.device.onStart = { error("reader preparation") }
            f.device.onStopRead = { error("reader cleanup") }
            f.device.onPrepareWrite = { error("writer preparation") }
            f.device.onReleaseWrite = { error("writer cleanup") }
            val writer = f.sources.acquire(plan(ConnectivitySwitch.WIFI), 0)
            val reader = f.sources.acquire(plan(ConnectivitySwitch.WIFI, null), 0)
            f.scheduler.drain()
            assertEquals(1, f.sources.cleanupFailureCount)
            f.device.onStart = null; f.device.onStopRead = null
            reader.ensureReady(); f.scheduler.drain()
            assertTrue(reader.ready); assertFalse(writer.ready)
            assertEquals(1, f.sources.cleanupFailureCount)
            f.device.onPrepareWrite = null; f.device.onReleaseWrite = null
            writer.ensureReady(); f.scheduler.drain()
            assertTrue(writer.ready); assertTrue(reader.ready)
            assertEquals(0, f.sources.cleanupFailureCount)
            assertEquals(1, f.device.binds)
            writer.close(); reader.close(); f.scheduler.drain()
        }
    }
    @Test fun deadGenerationCannotInvalidateOrCloseItsReplacement() {
        Fixture().use { f ->
            val reader = f.sources.acquire(plan(ConnectivitySwitch.WIFI, null), 0)
            f.scheduler.drain()
            val oldDeath = f.device.invalidate!!
            oldDeath(CapabilityUnavailable("old binder died"))
            reader.ensureReady(); f.scheduler.drain()
            assertTrue(reader.ready); assertEquals(2, f.device.binds)
            f.device.event(ConnectivitySnapshot.Switch(true))
            val revision = reader.revision; val closes = f.device.closes
            oldDeath(CapabilityUnavailable("late old death")); f.scheduler.drain()
            assertTrue(reader.ready); assertEquals(revision, reader.revision)
            assertEquals(closes, f.device.closes)
            assertEquals(ConnectivitySnapshot.Switch(true), reader.readSnapshot())
            reader.close(); f.scheduler.drain()
        }
    }
    @Test fun peerFiltersAndNetworkSemanticsPreserveMissingIdentityAndVpnMeaning() {
        for(id in ConnectivityCapabilities.connections) {
            val p = ConnectivityPlan(id, name = TextMatchSpec(listOf("device"), TextMatchMode.CONTAINS), address = "AA:BB:CC:DD:EE:FF")
            val predicate = ConnectivityPredicate(p)
            assertTrue(predicate.matches(ConnectivitySnapshot.Peers(listOf(ConnectivitySnapshot.Peer("my device", "aa:bb:cc:dd:ee:ff")))))
            assertFalse(predicate.matches(ConnectivitySnapshot.Peers(emptyList())))
            assertFalse(predicate.matches(ConnectivitySnapshot.Peers(listOf(ConnectivitySnapshot.Peer(null, "11:22:33:44:55:66")))))
            assertThrows(CapabilityUnavailable::class.java) { predicate.matches(ConnectivitySnapshot.Peers(listOf(ConnectivitySnapshot.Peer(null, p.address)))) }
        }
        DefaultNetworkType.entries.forEach { type ->
            val p = ConnectivityPredicate(ConnectivityPlan(ConnectivityCapabilities.NETWORK_TYPE, networkType = type))
            assertTrue(p.matches(ConnectivitySnapshot.Network(true, true, setOf(type))))
            assertFalse(p.matches(ConnectivitySnapshot.Network(false, false, emptySet())))
        }
    }
}
