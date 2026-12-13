package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.time.ZonedDateTime
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class StateConditionRuntimeTest {
    private fun plan(id: String, vararg values: Pair<String,String>) = SystemControls.parse(ScriptNode(provider=id, configuration=values.associate { it.first to JsonPrimitive(it.second) }))
    @Test fun batteryComparesRatioAndAllOperatorsWithoutTruncating() {
        val sample = StateConditionRuntime.Battery(1, 3, 2, true)
        for ((compare, expected) in mapOf("GT" to true,"GE" to true,"EQ" to false,"NE" to true,"LT" to false,"LE" to false))
            assertEquals(compare, expected, sample.matches(plan(StateConditions.BATTERY_LEVEL,"compare" to compare,"value" to "33")))
        assertTrue(StateConditionRuntime.Battery(3,4,3,true).matches(plan(StateConditions.BATTERY_LEVEL,"compare" to "EQ","value" to "75")))
        for (sampleInvalid in listOf(sample.copy(scale=0), sample.copy(level=-1), sample.copy(level=4), sample.copy(present=null), sample.copy(present=false)))
            assertThrows(CapabilityUnavailable::class.java) { sampleInvalid.matches(plan(StateConditions.BATTERY_LEVEL)) }
    }
    @Test fun chargingIncludesFullButNotPausedAndUnknownRemainsUnavailable() {
        for (status in 2..5) assertEquals(status in setOf(2,5), StateConditionRuntime.Battery(100,100,status,true).matches(plan(StateConditions.CHARGING)))
        for (status in listOf(null,1,0,9)) for (state in listOf("ON","OFF"))
            assertThrows(CapabilityUnavailable::class.java) { StateConditionRuntime.Battery(100,100,status,true).matches(plan(StateConditions.CHARGING,"state" to state)) }
    }
    @Test fun callWaitingAnySimAndStartupUnknownKeepTheirMeaning() {
        fun slot(front:Int,back:Int=0,coarse:Int?=0)=StateConditionRuntime.CallSlot(front,back,coarse)
        for (state in 1..4) assertTrue(StateConditionRuntime.inCall(listOf(slot(0),slot(state))))
        assertTrue(StateConditionRuntime.inCall(listOf(slot(0,2,1)))) // holding while another call rings
        assertTrue(StateConditionRuntime.inCall(listOf(slot(1,0,1)))) // active + waiting
        assertFalse(StateConditionRuntime.inCall(listOf(slot(7,0,2)))) // precise disconnect takes priority over stale coarse state
        assertFalse(StateConditionRuntime.inCall(listOf(slot(0,0,1)))) // only ringing
        assertThrows(CapabilityUnavailable::class.java) { StateConditionRuntime.inCall(listOf(slot(-1,-1,0))) } // startup is not evidence of idle
        assertTrue(StateConditionRuntime.inCall(listOf(slot(-1,-1,2))))
        assertThrows(CapabilityUnavailable::class.java) { StateConditionRuntime.inCall(listOf(slot(-1,-1,1))) }
        assertThrows(CapabilityUnavailable::class.java) { StateConditionRuntime.inCall(listOf(slot(-1,-1,null))) }
        assertTrue(StateConditionRuntime.inCall(listOf(slot(-1,-1,null),slot(1))))
    }
    @Test fun screenOnExcludesDozeAndOwnedPanelOverride() {
        assertTrue(StateConditionRuntime.screenOn(2,false))
        assertTrue(StateConditionRuntime.screenOn(5,false))
        assertFalse(StateConditionRuntime.screenOn(2,true))
        for (state in listOf(1,3,4,6)) assertFalse(StateConditionRuntime.screenOn(state,false))
        assertThrows(CapabilityUnavailable::class.java) { StateConditionRuntime.screenOn(0,false) }
    }
    @Test fun temporalPreparationNeedsNoServiceAndSharesOneClockPerConditionRound() {
        val clockReads=AtomicInteger()
        val controller=SystemControlController(SystemControlBackend { _,_->error("time must not bind a system service") },{0}, now={
            if(clockReads.incrementAndGet()==1)ZonedDateTime.parse("2026-11-20T23:59:59+08:00") else ZonedDateTime.parse("2026-11-21T00:00:00+08:00")
        })
        val range=controller.prepare(plan(StateConditions.TIME_RANGE,"start" to "23:00","end" to "02:00"))
        val friday=controller.prepare(plan(StateConditions.CALENDAR,"weekdays" to "5"))
        try {
            val token=RunToken().apply { nativeCondition=true }
            assertEquals(true,range.execute(emptyMap(),token));assertEquals(true,friday.execute(emptyMap(),token));assertEquals(1,clockReads.get())
            token.nativeSamples.clear();assertEquals(false,friday.execute(emptyMap(),token));assertEquals(2,clockReads.get())
        } finally { range.close();friday.close();controller.close();assertTrue(controller.awaitClosed(3000)) }
    }
    @Test fun batterySnapshotIsSharedOnlyWithinTheEvaluationAndNewDomainsStayIsolated() {
        val reads=AtomicInteger();val closes=AtomicInteger()
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val controller=SystemControlController(SystemControlBackend { domain,_ ->
            if(domain==ControlDomain.PACKAGE_STATE) { entered.countDown();check(release.await(5,TimeUnit.SECONDS)) }
            object:SystemControlBinding {
                override fun execute(plan:SystemControlPlan,token:RunToken):Nothing=error("condition only")
                override fun read(plan:SystemControlPlan,token:RunToken):Any { reads.incrementAndGet();return StateConditionRuntime.Battery(80,100,2,true) }
                override fun sampleKey(plan:SystemControlPlan):Any="battery"
                override fun matches(plan:SystemControlPlan,value:Any)=(value as StateConditionRuntime.Battery).matches(plan)
                override fun close() { closes.incrementAndGet() }
            }
        },{0})
        val pkg=controller.prepare(plan(StateConditions.APP,"packageName" to "com.hewei.fixture"))
        val level=controller.prepare(plan(StateConditions.BATTERY_LEVEL,"compare" to "GT","value" to "50"))
        val charge=controller.prepare(plan(StateConditions.CHARGING))
        try {
            val cancelled=RunToken();val waiting=pkg.execute(emptyMap(),cancelled) as PendingAction
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            val token=RunToken().apply { nativeCondition=true }
            assertEquals(true,(level.execute(emptyMap(),token) as PendingAction).future.get(5,TimeUnit.SECONDS))
            assertEquals(true,charge.execute(emptyMap(),token));assertEquals(1,reads.get())
            token.nativeSamples.clear()
            assertEquals(true,(charge.execute(emptyMap(),token) as PendingAction).future.get(5,TimeUnit.SECONDS));assertEquals(2,reads.get())
            cancelled.cancelled=true;assertTrue(waiting.future.isCompletedExceptionally)
            pkg.close();assertEquals(0,closes.get());release.countDown()
        } finally { release.countDown();pkg.close();level.close();charge.close();controller.close();assertTrue(controller.awaitClosed(5000)) }
        assertEquals(2,closes.get())
    }
    @Test fun realRegistrationSupportsAllAnyInversionNestedGroupsAndDeferredInputs() {
        fun node(id:String,vararg values:Pair<String,String>)=ScriptNode(provider=id,configuration=values.associate { it.first to JsonPrimitive(it.second) })
        val yes=node(StateConditions.TIME_RANGE,"start" to "23:00","end" to "02:00")
        val no=node(StateConditions.CALENDAR,"weekdays" to "1")
        val cases=listOf(
            RuleDefinition(hook=null,conditions=listOf(yes,no.copy(invert=true))),
            RuleDefinition(hook=null,conditionMode=ConditionMode.ANY,conditions=listOf(no,yes)),
            RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(
                FlowBranch(condition=FlowCondition(mode=ConditionMode.ALL,children=listOf(FlowCondition(node=yes),FlowCondition(node=no,invert=true))),
                    block=FlowBlock(listOf(node("test.state.marker")))))))))),
            RuleDefinition(hook=null,conditions=listOf(node(StateConditions.TIME_RANGE,"start" to "{start}","end" to "02:00")))
        )
        for (input in cases) {
            val done=CountDownLatch(1);var record:ExecutionRecord?=null;val actions=AtomicInteger()
            LocalRuntimeHost(null,ShellExecutor("/bin/sh")).use { host ->
                val controller=SystemControlController(SystemControlBackend { _,_->error("pure time condition reached platform") },{0},now={ZonedDateTime.parse("2026-11-20T23:30:00+08:00")})
                try {
                    RuleEngine("state-composition",host=host,configureHandlers={ handlers ->
                        SystemControlRuntime.register(handlers,host,controller)
                        handlers.register("test.state.marker",ActionHandler { _,_,_->actions.incrementAndGet();true },ConditionHandler { it as Boolean })
                    },changed={ if(it.status!=RunStatus.RUNNING) { record=it;done.countDown() } }).use { engine ->
                        val rule=if(input.actions.isEmpty())input.copy(actions=listOf(node("test.state.marker")))else input
                        engine.prepareRule(rule);engine.run(rule,mapOf("start" to "23:00"));assertTrue(done.await(10,TimeUnit.SECONDS))
                    }
                } finally { controller.close();assertTrue(controller.awaitClosed(3000)) }
            }
            assertEquals(record?.error,RunStatus.SUCCESS,record?.status);assertEquals(1,actions.get())
        }
    }
    @Test fun unknownNeverBecomesTrueThroughEngineInversion() {
        for (invert in listOf(false,true)) {
            val done=CountDownLatch(1);val actions=AtomicInteger();var record:ExecutionRecord?=null
            RuleEngine("state-unavailable",configureHandlers={ handlers ->
                handlers.register(StateConditions.IME,ActionHandler { _,_,_->throw CapabilityUnavailable("unknown") },ConditionHandler { it as Boolean })
                handlers.register("test.state.consume",ActionHandler { _,_,_->actions.incrementAndGet() },ConditionHandler { it as Boolean })
            },changed={ if(it.status!=RunStatus.RUNNING) { record=it;done.countDown() } }).use { engine ->
                val rule=RuleDefinition(hook=null,conditions=listOf(ScriptNode(provider=StateConditions.IME,invert=invert)),actions=listOf(ScriptNode(provider="test.state.consume")))
                engine.prepareRule(rule);engine.run(rule);assertTrue(done.await(10,TimeUnit.SECONDS))
            }
            assertEquals(0,actions.get());assertNotEquals(RunStatus.SUCCESS,record?.status)
        }
    }
}
