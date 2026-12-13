package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.*

class SystemControlRuntimeTest {
    private fun plan(id:String,vararg values:Pair<String,String>)=SystemControls.parse(ScriptNode(provider=id,configuration=values.associate { it.first to JsonPrimitive(it.second) }))
    private fun result(value:Any?):Any?=if(value is PendingAction)value.future.get(3,TimeUnit.SECONDS) else value
    private fun await(latch:CountDownLatch) { assertTrue("operation did not reach barrier",latch.await(3,TimeUnit.SECONDS)) }
    private open class Binding:SystemControlBinding {
        val writes=AtomicInteger();val reads=AtomicInteger();val closes=AtomicInteger();val closed=CountDownLatch(1)
        @Volatile var value=50.0
        @Volatile var cached:Any?=null
        @Volatile var alive=true
        override val valid get()=alive
        override fun execute(plan:SystemControlPlan,token:RunToken):Any? { writes.incrementAndGet();return "SUBMITTED" }
        override fun read(plan:SystemControlPlan,token:RunToken):Any { reads.incrementAndGet();return value }
        override fun matches(plan:SystemControlPlan,value:Any)=plan.compare(value as Double)
        override fun fastSample(plan:SystemControlPlan):Any?=cached
        override fun sampleKey(plan:SystemControlPlan):Any="shared actual value"
        override fun close() { closes.incrementAndGet();closed.countDown() }
    }
    @Test fun serviceAndCallOwnerSurviveRepeatedExecutionsAndOtherPreparedOwnersClosing() {
        val binding=Binding();val binds=AtomicInteger()
        val controller=SystemControlController(SystemControlBackend { _,_->binds.incrementAndGet();binding },{0})
        val first=controller.prepare(plan(SystemControls.VOLUME));val second=controller.prepare(plan(SystemControls.ADJUST))
        try {
            repeat(20) { assertEquals("SUBMITTED",result(first.execute(emptyMap(),RunToken()))) }
            first.close();assertEquals(0,binding.closes.get())
            result(second.execute(emptyMap(),RunToken()));assertEquals(1,binds.get());assertEquals(21,binding.writes.get())
        } finally { first.close();second.close();controller.close();assertTrue(controller.awaitClosed(3000)) }
        assertEquals(1,binding.closes.get())
    }
    @Test fun dndRunsIndependentlyOfBlockedNotificationEnumeration() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val controller=SystemControlController(SystemControlBackend { domain,_->
            if(domain==ControlDomain.NOTIFICATIONS) { entered.countDown();await(release) };Binding()
        },{0})
        val query=controller.prepare(plan(SystemControls.NOTIFICATIONS));val dnd=controller.prepare(plan(SystemControls.DND,"mode" to "TOGGLE"))
        try {
            val pending=query.execute(emptyMap(),RunToken()) as PendingAction;await(entered)
            assertEquals("SUBMITTED",result(dnd.execute(emptyMap(),RunToken())))
            release.countDown();result(pending)
        } finally { release.countDown();query.close();dnd.close();controller.close();assertTrue(controller.awaitClosed(3000)) }
    }
    @Test fun blockedPreparationDoesNotBlockUnrelatedAudioOrCancellation() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val sms=Binding();val audio=Binding()
        val controller=SystemControlController(SystemControlBackend { domain,_->if(domain==ControlDomain.SMS_QUERY){entered.countDown();await(release);sms}else audio },{0})
        val query=controller.prepare(plan(SystemControls.SMS));val volume=controller.prepare(plan(SystemControls.VOLUME));val token=RunToken()
        try {
            val pending=query.execute(emptyMap(),token) as PendingAction;await(entered)
            assertEquals("SUBMITTED",result(volume.execute(emptyMap(),RunToken())))
            token.cancelled=true
            assertTrue(pending.future.isCompletedExceptionally);query.close();assertEquals(0,sms.closes.get())
            release.countDown();await(sms.closed);assertEquals(0,sms.writes.get())
        } finally { release.countDown();query.close();volume.close();controller.close();assertTrue(controller.awaitClosed(3000)) }
    }
    @Test fun deadlineCompletesWhilePlatformCallIsStillBlockedAndRetainsItsOwner() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val binding=object:Binding() { override fun execute(plan:SystemControlPlan,token:RunToken):Any { entered.countDown();await(release);return "SUBMITTED" } }
        val controller=SystemControlController(SystemControlBackend { _,_->binding },{0});val prepared=controller.prepare(plan(SystemControls.VOLUME))
        try {
            val token=RunToken().apply { deadlineNanos=System.nanoTime()+TimeUnit.SECONDS.toNanos(1) }
            val pending=prepared.execute(emptyMap(),token) as PendingAction;await(entered);prepared.close()
            val error=assertThrows(ExecutionException::class.java) { pending.future.get(3,TimeUnit.SECONDS) }
            assertTrue(error.cause is DeadlineExceeded);assertEquals(0,binding.closes.get());assertFalse(controller.isIdle)
            release.countDown();await(binding.closed)
        } finally { release.countDown();prepared.close();controller.close();assertTrue(controller.awaitClosed(3000)) }
    }
    @Test fun observedNetworkRequestsReceiveControllerDeadlinesBeforePlatformPreparation() {
        for(provider in listOf(SystemStateCapabilities.CONNECT, SystemStateCapabilities.DATA_SIM)) {
            val captured = AtomicLong(Long.MAX_VALUE)
            val binding = object: Binding() {
                override fun execute(plan:SystemControlPlan, token:RunToken):Any {
                    captured.set(token.deadlineNanos)
                    return "SUBMITTED"
                }
            }
            val controller = SystemControlController(SystemControlBackend { _, _ -> binding }, { 0 })
            val configuration = if(provider == SystemStateCapabilities.CONNECT)
                plan(provider, "networkId" to "1", "ssid" to "Hukori fixture") else plan(provider)
            val prepared = controller.prepare(configuration)
            try {
                val before = System.nanoTime()
                assertEquals("SUBMITTED", result(prepared.execute(emptyMap(), RunToken())))
                val after = System.nanoTime()
                assertTrue(captured.get() in (before + TimeUnit.SECONDS.toNanos(30))..(after + TimeUnit.SECONDS.toNanos(30)))
                val inherited = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                result(prepared.execute(emptyMap(), RunToken().apply { deadlineNanos = inherited }))
                assertEquals(inherited, captured.get())
            } finally { prepared.close(); controller.close(); assertTrue(controller.awaitClosed(3000)) }
        }
    }
    @Test fun cancellationDuringAsynchronousSmsDoesNotDestroyInFlightState() {
        val submitted=CountDownLatch(1);val cancelled=CountDownLatch(1);val actual=CompletableFuture<Any?>()
        val binding=object:Binding() { override fun execute(plan:SystemControlPlan,token:RunToken):Any { submitted.countDown();return ControlPending(actual) { cancelled.countDown() } } }
        val controller=SystemControlController(SystemControlBackend { _,_->binding },{0})
        val prepared=controller.prepare(plan(SystemControls.SEND_SMS,"address" to "fixture","body" to "fixture"));val token=RunToken()
        try {
            val pending=prepared.execute(emptyMap(),token) as PendingAction;await(submitted);prepared.close();token.cancelled=true;await(cancelled)
            assertTrue(pending.future.isCompletedExceptionally);assertEquals(0,binding.closes.get())
            actual.complete("LATE");await(binding.closed);assertTrue(pending.future.isCompletedExceptionally)
        } finally { actual.complete("LATE");prepared.close();controller.close();assertTrue(controller.awaitClosed(3000)) }
    }
    @Test fun oneConditionRoundSharesActualSampleAndWarmSnapshotAvoidsQueuedTasks() {
        val binding=Binding();val controller=SystemControlController(SystemControlBackend { _,_->binding },{0})
        val low=controller.prepare(plan(SystemControls.VOLUME_MATCH,"value" to "25"));val high=controller.prepare(plan(SystemControls.VOLUME_MATCH,"value" to "75"))
        try {
            val token=RunToken().apply { nativeCondition=true }
            assertEquals(true,result(low.execute(emptyMap(),token)));binding.value=90.0
            assertEquals(false,high.execute(emptyMap(),token));assertEquals(1,binding.reads.get())
            token.nativeSamples.clear();assertEquals(true,result(high.execute(emptyMap(),token)));assertEquals(2,binding.reads.get())
            binding.cached=90.0
            repeat(5000) { assertEquals(true,high.execute(emptyMap(),RunToken())) }
            assertEquals(2,binding.reads.get());assertEquals(0,binding.writes.get())
        } finally { low.close();high.close();controller.close();assertTrue(controller.awaitClosed(3000)) }
    }
    @Test fun physicalResourceRequestsStayFifoAndCancelledQueuedWritesAreRemoved() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val order=CopyOnWriteArrayList<Int>()
        val binding=object:Binding() { override fun execute(plan:SystemControlPlan,token:RunToken):Any {
            val value=plan.int("value");if(value==1){entered.countDown();await(release)};order+=value;return "SUBMITTED"
        } }
        val controller=SystemControlController(SystemControlBackend { _,_->binding },{0})
        val scripts=(1..3).map { controller.prepare(plan(SystemControls.VOLUME,"unit" to "INDEX","value" to "$it")) }
        try {
            val first=scripts[0].execute(emptyMap(),RunToken());await(entered)
            val second=scripts[1].execute(emptyMap(),RunToken());val token=RunToken();val third=scripts[2].execute(emptyMap(),token) as PendingAction
            token.cancelled=true;release.countDown();result(first);result(second)
            assertEquals(listOf(1,2),order);assertTrue(third.future.isCompletedExceptionally)
        } finally { release.countDown();scripts.forEach { it.close() };controller.close();assertTrue(controller.awaitClosed(3000)) }
    }
    @Test fun overloadIsBoundedAndNeverRetriesDroppedWrites() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val calls=AtomicInteger()
        val binding=object:Binding() { override fun execute(plan:SystemControlPlan,token:RunToken):Any { calls.incrementAndGet();entered.countDown();await(release);return "SUBMITTED" } }
        val controller=SystemControlController(SystemControlBackend { _,_->binding },{0});val script=controller.prepare(plan(SystemControls.VOLUME))
        val tokens=(0 until 70).map { RunToken() }
        try {
            val pending=tokens.map { script.execute(emptyMap(),it) as PendingAction };await(entered)
            assertEquals(6,pending.count { it.future.isCompletedExceptionally })
            tokens.forEach { it.cancelled=true };release.countDown();script.close();await(binding.closed)
            assertEquals(1,calls.get())
        } finally { release.countDown();tokens.forEach { it.cancelled=true };script.close();controller.close();assertTrue(controller.awaitClosed(3000)) }
    }
    @Test fun staleBindingsAreReleasedAndUserSwitchCannotWriteThroughOldPreparation() {
        val user=AtomicInteger();val first=Binding();val second=Binding();val binds=AtomicInteger()
        val controller=SystemControlController(SystemControlBackend { _,_->if(binds.getAndIncrement()==0)first else second },user::get)
        val script=controller.prepare(plan(SystemControls.VOLUME))
        try {
            result(script.execute(emptyMap(),RunToken()));first.alive=false
            result(script.execute(emptyMap(),RunToken()));assertEquals(1,first.closes.get());assertEquals(1,second.writes.get())
            controller.reset();user.set(10)
            assertThrows(IllegalStateException::class.java) { script.execute(emptyMap(),RunToken()) }
        } finally { script.close();controller.close();assertTrue(controller.awaitClosed(3000)) }
    }
    @Test fun failedUnregisterRetainsOwnerUntilExplicitCleanupRetry() {
        val fail=AtomicBoolean(true);val failed=CountDownLatch(1)
        val binding=object:Binding() { override fun close() { if(fail.get())throw IllegalStateException("fixture unregister failure");super.close() } }
        val controller=SystemControlController(SystemControlBackend { _,_->binding },{0}) { failed.countDown() }
        val script=controller.prepare(plan(SystemControls.VOLUME));result(script.execute(emptyMap(),RunToken()));script.close();await(failed)
        assertEquals(1,controller.cleanupFailures);assertFalse(controller.isIdle)
        fail.set(false);controller.close();controller.retryFailedCleanup();assertTrue(controller.awaitClosed(3000));assertEquals(1,binding.closes.get())
    }
    @Test fun closeWaitsForRetiringBindingAndRetainsAHandleThatFailsAfterClosing() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val failed=CountDownLatch(1)
        val fail=AtomicBoolean(true)
        val binding=object:Binding() { override fun close() {
            entered.countDown();await(release)
            if(fail.get())throw IllegalStateException("late cleanup failure")
            super.close()
        } }
        val controller=SystemControlController(SystemControlBackend { _,_->binding },{0}) { failed.countDown() }
        val script=controller.prepare(plan(SystemControls.VOLUME));result(script.execute(emptyMap(),RunToken()))
        script.close();await(entered);controller.close()
        assertFalse(controller.isIdle);assertFalse(controller.awaitClosed(5))
        release.countDown();await(failed);assertEquals(1,controller.cleanupFailures)
        fail.set(false);controller.retryFailedCleanup()
        assertTrue(controller.awaitClosed(3000));assertEquals(1,binding.closes.get())
    }
    @Test fun partiallyInitializedBindingIsRetainedAndExplicitlyReleasedOnClose() {
        val releases=AtomicInteger();val fail=AtomicBoolean(true)
        val owned=AutoCloseable { releases.incrementAndGet();if(fail.get())error("cleanup failed") }
        val controller=SystemControlController(SystemControlBackend { _,_->throw ControlBindingFailure(owned,IllegalStateException("binding failed")) },{0})
        val script=controller.prepare(plan(SystemControls.DND))
        assertThrows(ExecutionException::class.java) { result(script.execute(emptyMap(),RunToken())) }
        assertFalse(controller.isIdle)
        fail.set(false);script.close();controller.close();assertTrue(controller.awaitClosed(3000))
        assertEquals(1,releases.get())
    }
    @Test fun blockedConditionCannotRepublishIntoClearedEngineSamplesAfterCancellation() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val binding=object:Binding() { override fun read(plan:SystemControlPlan,token:RunToken):Any { entered.countDown();await(release);return 50.0 } }
        val controller=SystemControlController(SystemControlBackend { _,_->binding },{0})
        val script=controller.prepare(plan(SystemControls.VOLUME_MATCH));val token=RunToken().apply { nativeCondition=true }
        val pending=script.execute(emptyMap(),token) as PendingAction;await(entered)
        token.cancelled=true;assertTrue(pending.future.isCompletedExceptionally);token.nativeSamples.clear()
        script.close();release.countDown();controller.close();assertTrue(controller.awaitClosed(3000))
        assertTrue(token.nativeSamples.isEmpty())
    }

    @Test fun maximumAsynchronousBurstCancelsOnceAndDrainsCleanupWithoutLosingOwners() {
        val ready=CountDownLatch(64);val cancels=AtomicInteger()
        val binding=object:Binding() { override fun execute(plan:SystemControlPlan,token:RunToken):Any {
            val actual=CompletableFuture<Any?>();ready.countDown()
            return ControlPending(actual) { cancels.incrementAndGet();actual.complete(null) }
        } }
        val controller=SystemControlController(SystemControlBackend { _,_->binding },{0})
        val script=controller.prepare(plan(SystemControls.SEND_SMS,"address" to "fixture","body" to "fixture"))
        val tokens=List(64) { RunToken() }
        val pending=tokens.map { script.execute(emptyMap(),it) as PendingAction };await(ready)
        tokens.forEach { it.cancelled=true };script.close();controller.close()
        assertTrue(controller.awaitClosed(3000));assertTrue(pending.all { it.future.isCompletedExceptionally })
        assertEquals(64,cancels.get());assertEquals(1,binding.closes.get())
    }

    @Test fun coldAwakeConditionsReadMemoryEvenWhilePowerAndLockAreBlocked() {
        val entered=CountDownLatch(2);val release=CountDownLatch(1);val binds=AtomicInteger()
        var snapshot=AwakeSnapshot(false,false)
        val controller=SystemControlController(object:SystemControlBackend {
            override fun awakeSnapshot(user:Int)=snapshot
            override fun bind(domain:ControlDomain,user:Int):SystemControlBinding {
                binds.incrementAndGet()
                return object:Binding() {override fun execute(plan:SystemControlPlan,token:RunToken):Any {
                    if(domain==ControlDomain.POWER || domain==ControlDomain.LOCK) {entered.countDown();await(release)}
                    return "SUBMITTED"
                }}
            }
        },{0})
        val wake=controller.prepare(plan(SystemControls.WAKE));val lock=controller.prepare(plan(SystemControls.LOCK))
        val awake=controller.prepare(plan(SystemControls.AWAKE));val enabled=controller.prepare(plan(SystemControls.AWAKE_MATCH))
        val active=controller.prepare(plan(SystemControls.AWAKE_MATCH,"awakeKind" to "ACTIVE"))
        try {
            val first=wake.execute(emptyMap(),RunToken());val second=lock.execute(emptyMap(),RunToken());await(entered)
            repeat(100) {assertEquals(false,enabled.execute(emptyMap(),RunToken()));assertEquals(false,active.execute(emptyMap(),RunToken()))}
            assertEquals(2,binds.get());assertEquals("SUBMITTED",result(awake.execute(emptyMap(),RunToken())))
            snapshot=AwakeSnapshot(true,true)
            val token=RunToken().apply {nativeCondition=true}
            assertEquals(true,enabled.execute(emptyMap(),token));snapshot=AwakeSnapshot(false,false)
            assertEquals(true,active.execute(emptyMap(),token))
            token.nativeSamples.clear();snapshot=AwakeSnapshot(true,false,false)
            assertThrows(CapabilityUnavailable::class.java) {active.execute(emptyMap(),RunToken())}
            release.countDown();result(first);result(second)
        } finally {release.countDown();listOf(wake,lock,awake,enabled,active).forEach {it.close()};controller.close();assertTrue(controller.awaitClosed(3000))}
    }
    @Test fun serviceLifetimeAndDispatchedCleanupPreventPrematureWorkerShutdown() {
        val controller=SystemControlController(SystemControlBackend {_,_->Binding()},{0})
        val lifetime=controller.retainLifetime();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        controller.dispatch(ControlDomain.AWAKE) {entered.countDown();await(release);lifetime.close()}
        await(entered);controller.close()
        assertFalse(controller.awaitClosed(1));assertFalse(controller.isIdle)
        release.countDown();assertTrue(controller.awaitClosed(3000))
    }
    @Test fun failedGlobalCleanupKeepsLaneAvailableForAnExplicitRetryAfterClose() {
        val failed=CountDownLatch(1)
        val controller=SystemControlController(SystemControlBackend {_,_->Binding()},{0}) {failed.countDown()}
        val lifetime=controller.retainLifetime()
        controller.dispatch(ControlDomain.AWAKE) {error("owned-unhook-failed")}
        await(failed);controller.close();assertFalse(controller.awaitClosed(1))
        controller.dispatch(ControlDomain.AWAKE) {lifetime.close()}
        assertTrue(controller.awaitClosed(3000))
    }

    @Test fun controlRequestsShareExecutionResourcesAndRetainTheirExactCommandOrigin() {
        val closed=AtomicInteger();val identity=AtomicReference<Any>();val origin=AtomicReference<RuleDefinition>()
        val rule=RuleDefinition(name="focus-owner",hook=null,automatic=false)
        val binding=object:Binding() { override fun execute(plan:SystemControlPlan,token:RunToken):Any {
            identity.set(token.executionIdentity);origin.set(token.commandDefinition)
            token.ownUntilExecutionEnds(AutoCloseable { closed.incrementAndGet() });return "COMPLETED"
        } }
        val controller=SystemControlController(SystemControlBackend { _,_->binding },{0})
        val prepared=controller.prepare(plan(ApplicationServices.FOCUS))
        val root=RunToken().apply { commandOwner=rule.id;commandDefinition=rule }
        try {
            result(prepared.execute(emptyMap(),root))
            assertSame(root.executionIdentity,identity.get());assertEquals(rule,origin.get());assertEquals(0,closed.get())
            root.executionResources.close();assertEquals(1,closed.get())
            result(prepared.execute(emptyMap(),root));assertEquals(2,closed.get())
        } finally { prepared.close();root.executionResources.close();controller.close();assertTrue(controller.awaitClosed(3000)) }
    }

    @Test fun terminalCleanupSurvivesAFullDomainQueueAndStaysOnItsWorker() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val delivered=CountDownLatch(1)
        val controller=SystemControlController(SystemControlBackend { _,_->Binding() },{0})
        val lifetime=controller.retainLifetime();val events=AtomicInteger();val thread=AtomicReference<String>()
        try {
            controller.dispatch(ControlDomain.AUDIO_FOCUS) { entered.countDown();await(release) };await(entered)
            repeat(64) { controller.dispatch(ControlDomain.AUDIO_FOCUS) {} }
            val key=Any()
            repeat(20) { controller.dispatchTerminal(ControlDomain.AUDIO_FOCUS,key) { thread.set(Thread.currentThread().name);events.incrementAndGet();delivered.countDown() } }
            release.countDown();await(delivered)
            assertEquals(1,events.get());assertTrue(thread.get().contains("audio_focus-work"))
        } finally { release.countDown();lifetime.close();controller.close();assertTrue(controller.awaitClosed(3000)) }
    }

}
