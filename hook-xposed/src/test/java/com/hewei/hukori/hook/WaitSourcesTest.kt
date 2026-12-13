package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class WaitSourcesTest {
    private val references=object:InputReferences.Source {
        override fun names(kind:InputReferences.Kind)=emptyList<String>()
        override fun get(kind:InputReferences.Kind,name:String):InputReferences.Value?=null
    }
    private fun event()=TriggerInstance(spec=TriggerSpec(Providers.BROADCAST,broadcast=BroadcastSpec(setOf("hukori.WAKE"))))
    private fun request(wake:List<TriggerInstance>,quit:List<TriggerInstance> = emptyList()) = WaitObservationRequest("wait","owner",0,emptyList(),wake,quit,references)
    @Test fun normalizedAndRetiredRowsKeepTheirPrivateOwnershipAndOriginalQuitIds() {
        val changes=AtomicInteger();val events=WaitEventSubscriptions({0},{changes.incrementAndGet()});val updates=mutableListOf<WaitUpdate>()
        val wake=event();val quit=event()
        val lease=events.subscribe(request(listOf(wake),listOf(quit)),listOf(wake,quit),updates::add)
        val row=events.rules().single().copy(name="normalized")
        assertTrue(events.owns(row));assertNotEquals(quit.id,row.triggerInstances()[1].id)
        events.prepared(emptyMap(),setOf(row.id));assertFalse(lease.ready.isDone)
        events.prepared(emptyMap());assertTrue(lease.ready.isDone)
        assertTrue(events.deliver(row,TriggerEvent(provider=Providers.BROADCAST,userId=0,triggerIds=listOf(row.triggerInstances()[1].id))))
        assertTrue(updates.single().quit);assertEquals(listOf(quit.id),updates.single().event!!.triggerIds)
        lease.close();assertTrue(events.rules().isEmpty());assertEquals(2,changes.get())
        assertTrue(events.deliver(row,TriggerEvent(provider=Providers.BROADCAST,userId=0)));assertEquals(1,updates.size)
        assertFalse(events.owns(RuleDefinition(id="unrelated")));events.close()
    }
    @Test fun errorsAbortPreparationOnceAndStaleCapturesNeverResumeAWait() {
        val events=WaitEventSubscriptions({0},{});val updates=mutableListOf<WaitUpdate>();val wake=event()
        val lease=events.subscribe(request(listOf(wake)),listOf(wake),updates::add)
        val row=events.rules().single()
        events.deliver(row,TriggerEvent(provider=Providers.BROADCAST,userId=0,capturedNanos=0,triggerIds=listOf(row.triggerInstances().single().id)))
        assertTrue(updates.isEmpty())
        events.problem(Providers.BROADCAST,"lost");events.problem(Providers.BROADCAST,"lost again")
        assertTrue(lease.ready.isCompletedExceptionally);assertEquals(1,updates.size)
        assertTrue(updates.single().failure is CapabilityUnavailable)
        lease.close();events.close()
    }
    @Test fun broadcastSourceAndDropFailuresOnlyAffectTheirOwnStage() {
        val waits = WaitEventSubscriptions({ 0 }, {})
        val high = event()
        val ordinary = TriggerInstance(spec = BroadcastTriggers.newSpec())
        val highUpdates = mutableListOf<WaitUpdate>()
        val ordinaryUpdates = mutableListOf<WaitUpdate>()
        val one = waits.subscribe(request(listOf(high)), listOf(high), highUpdates::add)
        val two = waits.subscribe(request(listOf(ordinary)), listOf(ordinary), ordinaryUpdates::add)
        try {
            waits.problem(BroadcastTriggers.sourceKey(BroadcastMode.PRIVILEGED), "high unavailable")
            assertTrue(one.ready.isCompletedExceptionally)
            assertTrue(highUpdates.single().failure is CapabilityUnavailable)
            assertFalse(two.ready.isDone)
            assertTrue(ordinaryUpdates.isEmpty())
            waits.dropped(TriggerEvent(provider = Providers.BROADCAST, userId = 0), "high drop")
            assertTrue(ordinaryUpdates.isEmpty())
            waits.dropped(TriggerEvent(provider = Providers.BROADCAST, userId = 0,
                values = mapOf("broadcastMode" to kotlinx.serialization.json.JsonPrimitive("RECEIVER"))), "receiver drop")
            assertTrue(two.ready.isCompletedExceptionally)
            assertTrue(ordinaryUpdates.single().failure is CapabilityUnavailable)
        } finally { one.close(); two.close(); waits.close() }
    }
    @Test fun capturedEventSurvivesUnrelatedPlanUpdateWithoutRunningNewRules() {
        val events=WaitEventSubscriptions({0},{})
        val updates=mutableListOf<WaitUpdate>();val wake=event()
        val router=TriggerRouter(inputSource={rule,event->requireNotNull(events.references(rule.id,event))})
        events.subscribe(request(listOf(wake)),listOf(wake),updates::add).use {
            router.replace(events.rules(),1)
            val captured=TriggerEvent(provider=Providers.BROADCAST,userId=0,
                values=mapOf("action" to kotlinx.serialization.json.JsonPrimitive("hukori.WAKE")))
            val ordinary=RuleDefinition(id="ordinary",hook=null,triggers=listOf(wake))
            router.replace(events.rules()+ordinary,2)
            val gate=TriggerDeliveryGate(Any(),{0},{router.plan})
            assertFalse(gate.deliver(captured,1) { fail("Old capture must not execute the new command plan") })
            events.dispatchCaptured(router,captured,router.plan)
            assertEquals(listOf(wake.id),updates.single().event!!.triggerIds)
            assertNull(updates.single().failure)
            val nonMatch=captured.copy(id="different",values=mapOf("action" to kotlinx.serialization.json.JsonPrimitive("hukori.OTHER")))
            events.dispatchCaptured(router,nonMatch,router.plan);assertEquals(1,updates.size)
        }
        events.close()
    }
    @Test fun capturedEventsCannotReachLaterRetiredOrOtherUserWaits() {
        var user=0
        val events=WaitEventSubscriptions({user},{})
        val wake=event();val first=mutableListOf<WaitUpdate>();val later=mutableListOf<WaitUpdate>()
        val router=TriggerRouter()
        val one=events.subscribe(request(listOf(wake)),listOf(wake),first::add)
        val captured=TriggerEvent(provider=Providers.BROADCAST,userId=0,
            values=mapOf("action" to kotlinx.serialization.json.JsonPrimitive("hukori.WAKE")))
        val two=events.subscribe(request(listOf(wake)),listOf(wake),later::add)
        router.replace(events.rules(),2)
        try {
            events.dispatchCaptured(router,captured,router.plan)
            assertEquals(1,first.size);assertTrue(later.isEmpty())
            user=10;events.dispatchCaptured(router,captured,router.plan);assertEquals(1,first.size)
            user=0;one.close();events.dispatchCaptured(router,captured,router.plan)
            assertEquals(1,first.size);assertTrue(later.isEmpty())
        } finally { one.close();two.close();events.close() }
    }
    @Test fun aFailedSourceCannotResumeThroughCapturedEventDelivery() {
        val events=WaitEventSubscriptions({0},{})
        val wake=event();val updates=mutableListOf<WaitUpdate>();val router=TriggerRouter()
        events.subscribe(request(listOf(wake)),listOf(wake),updates::add).use {
            router.replace(events.rules(),1)
            events.problem(Providers.BROADCAST,"source retired")
            val captured=TriggerEvent(provider=Providers.BROADCAST,userId=0,
                values=mapOf("action" to kotlinx.serialization.json.JsonPrimitive("hukori.WAKE")))
            events.dispatchCaptured(router,captured,router.plan)
            assertEquals(1,updates.size);assertTrue(updates.single().failure is CapabilityUnavailable)
        }
        events.close()
    }
    @Test fun thirtyTwoUserEventsCanCoexistWithBothDeviceDependencies() {
        val events=WaitEventSubscriptions({0},{});val configured=List(32) { event() }
        val dependencies=listOf(DeviceTriggers.BATTERY_LEVEL,DeviceTriggers.IME).map { TriggerInstance(spec=TriggerSpec(it)) }
        events.subscribe(request(configured),configured+dependencies,{}).use { assertEquals(34,events.rules().single().triggerInstances().size) }
        assertThrows(IllegalArgumentException::class.java) { events.subscribe(request(configured),configured+dependencies+event(),{}) }
        events.close()
    }
    @Test fun menuFailuresAreScopedToTheMenuAndExecutionUser() {
        var user=0
        val events=WaitEventSubscriptions({user},{})
        fun menu(id:String)=TriggerInstance(spec=TriggerSpec(ExternalTriggers.MENU,configuration=mapOf("menuId" to kotlinx.serialization.json.JsonPrimitive(id))))
        val a=menu("a");val b=menu("b")
        val first=mutableListOf<WaitUpdate>();val otherMenu=mutableListOf<WaitUpdate>();val otherUser=mutableListOf<WaitUpdate>()
        val one=events.subscribe(request(listOf(a)),listOf(a),first::add)
        val two=events.subscribe(request(listOf(b)),listOf(b),otherMenu::add)
        user=10
        val three=events.subscribe(request(listOf(a)).copy(user=10),listOf(a),otherUser::add)
        try {
            events.menuFailure(0,setOf("a"),"install failed");events.menuFailure(0,setOf("a"),"duplicate")
            assertTrue(one.ready.isCompletedExceptionally)
            assertTrue(first.single().failure is CapabilityUnavailable)
            assertFalse(two.ready.isDone);assertTrue(otherMenu.isEmpty())
            assertFalse(three.ready.isDone);assertTrue(otherUser.isEmpty())
        } finally { one.close();two.close();three.close();events.close() }
        assertTrue(events.rules().isEmpty())
    }
    @Test fun busKeepsTheFirstTransitionAsSeedAndPropagatesFailureOutsidePredicateEvaluation() {
        val bus=WaitStateBus();val updates=mutableListOf<Boolean>();val failures=mutableListOf<Throwable>()
        val node=ScriptNode();fun sample(value:Boolean)=ObservedCondition { _,_->value }
        val lease=bus.subscribe("0:app:test",failures::add) { updates+=it.matches(node,references) }
        bus.publish("0:app:test",sample(true));bus.publish("0:app:test",sample(false));bus.seed("0:app:test",sample(true))
        assertTrue(lease.initial.get().matches(node,references));assertEquals(listOf(false),updates)
        bus.failMatching({it.startsWith("0:app:")},CapabilityUnavailable("capture"))
        assertEquals("capture",failures.single().message)
        lease.close();assertFalse(bus.has("0:app:test"))
    }
    @Test fun sourceOwnersSharePreparationAndOnlyTheLastOwnerReleases() {
        val prepared=AtomicInteger();val closed=AtomicInteger();val pool=WaitSourcePool { throw AssertionError(it) }
        val first=pool.acquire("shared") { source -> prepared.incrementAndGet();source.own(AutoCloseable { closed.incrementAndGet() }) }
        val second=pool.acquire("shared") { error("duplicate preparation") }
        first.first.get(3,TimeUnit.SECONDS);second.first.get(3,TimeUnit.SECONDS)
        first.second.close();assertEquals(0,closed.get());second.second.close();second.second.close()
        pool.close();assertTrue(pool.awaitClosed(3000));assertEquals(1,prepared.get());assertEquals(1,closed.get())
    }
    @Test fun busReportsFailuresBeforeAnyInitialSampleIsAvailable() {
        val bus=WaitStateBus();val failures=mutableListOf<Throwable>()
        bus.subscribe("0:screen",failures::add) {}.use { first ->
            bus.fail("0:screen",CapabilityUnavailable("initial source failed"))
            assertTrue(first.initial.isCompletedExceptionally);assertEquals(1,failures.size)
            bus.subscribe("0:screen",failures::add) {}.use { second ->
                assertTrue(second.initial.isCompletedExceptionally);assertEquals(2,failures.size)
            }
        }
        assertFalse(bus.has("0:screen"))
    }
    @Test fun failedPredecessorCleanupCannotBeBypassedByRetiringAnEmptySuccessor() {
        val failures=LinkedBlockingQueue<Throwable>();val pool=WaitSourcePool { failures.offer(it) }
        val allowClose=java.util.concurrent.atomic.AtomicBoolean(false);val closes=AtomicInteger()
        val first=pool.acquire("same") { source -> source.own(AutoCloseable {
            closes.incrementAndGet();check(allowClose.get()) { "retained handle" }
        }) }
        try {
            first.first.get(3,TimeUnit.SECONDS);first.second.close()
            assertNotNull(failures.poll(3,TimeUnit.SECONDS))
            val second=pool.acquire("same") { error("must not prepare over failed close") }
            assertEquals("retained handle",assertThrows(ExecutionException::class.java) { second.first.get(3,TimeUnit.SECONDS) }.cause!!.message)
            second.second.close();second.second.retired.get(3,TimeUnit.SECONDS)
            // The empty successor has physically exited, but the older handle is retained.
            val third=pool.acquire("same") { error("must retain predecessor barrier") }
            assertEquals("retained handle",assertThrows(ExecutionException::class.java) { third.first.get(3,TimeUnit.SECONDS) }.cause!!.message)
            third.second.close();allowClose.set(true)
            pool.close();assertTrue(pool.awaitClosed(3000));assertEquals(2,closes.get())
        } finally { allowClose.set(true);pool.close() }
    }
    @Test fun sourceCloseDuringInitializationWaitsForPhysicalExit() {
        val entered=CountDownLatch(1);val finish=CompletableFuture<Unit>();val closed=AtomicInteger()
        val pool=WaitSourcePool { throw AssertionError(it) }
        try {
            val owner=pool.acquire("slow") { source ->
                entered.countDown();finish.join();source.own(AutoCloseable { closed.incrementAndGet() })
            }
            assertTrue(entered.await(3,TimeUnit.SECONDS));owner.second.close();pool.close()
            assertFalse(pool.awaitClosed(10));assertEquals(0,closed.get())
            finish.complete(Unit);assertTrue(pool.awaitClosed(3000));assertEquals(1,closed.get())
        } finally { finish.complete(Unit);pool.close() }
    }
}
