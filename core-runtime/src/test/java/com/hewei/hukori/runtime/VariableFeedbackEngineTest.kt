package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Exercises the actual registry -> router -> admission -> action -> registry path, not a reducer. */
class VariableFeedbackEngineTest {
    private fun rule(id:String,watch:String,write:String)=RuleDefinition(id=id,name=id,hook=null,enabled=true,
        triggers=listOf(TriggerInstance(id="trigger-$id",tag=id,spec=TriggerSpec(VariableTriggers.ID,configuration=mapOf("name" to JsonPrimitive(watch))))),
        actions=listOf(ScriptNode(provider="owned.feedback",configuration=mapOf("write" to JsonPrimitive(write)))))

    private fun transit(disable:Boolean) {
        val host=LocalRuntimeHost(null,ShellExecutor("/bin/sh"))
        val registry=host.variables
        registry.create(registry.global,"a",VariableKind.INT,0L);registry.create(registry.global,"b",VariableKind.INT,0L)
        val rules=listOf(rule("A","a","b"),rule("B","b","a"));val router=TriggerRouter();router.replace(rules,1)
        val count=AtomicInteger();val successes=CountDownLatch(8);val inTransit=CountDownLatch(1);val release=CountDownLatch(1);val delivered=CountDownLatch(1)
        val causes=CopyOnWriteArrayList<VariableFeedback>();val errors=LinkedBlockingQueue<ExecutionRecord>()
        val engine=RuleEngine("feedback",host=host,changed={if(it.status==RunStatus.SUCCESS)successes.countDown() else if(it.status!=RunStatus.RUNNING)errors.add(it)},configureHandlers={ h ->
            h.register("owned.feedback",ActionHandler { n,_,t ->
                t.check();count.incrementAndGet()
                registry.modify(registry.global,(n.configuration.getValue("write") as JsonPrimitive).content,"Plus1",null)
                true
            },ConditionHandler{it==true})
        })
        rules.forEach(engine::prepareRule)
        val subscription=registry.occurrences.subscribe { occurrence ->
            causes+=occurrence.feedback
            if(causes.size==9) {inTransit.countDown();check(release.await(10,TimeUnit.SECONDS))}
            val view=router.plan
            router.dispatch(occurrence.event(0),view) { r,e -> engine.enqueueVariableTrigger(r,e,occurrence.feedback) { router.plan===view } }
            if(causes.size==9)delivered.countDown()
        }
        try {
            registry.modify(registry.global,"a","Plus1",null)
            assertTrue("feedback must pass both rules more than once",inTransit.await(15,TimeUnit.SECONDS))
            assertTrue(successes.await(5,TimeUnit.SECONDS));assertEquals(8,count.get());assertTrue(errors.toString(),errors.isEmpty())
            assertTrue(causes.all{it===causes.first()});assertFalse(causes.first().cancelled)
            if(disable) {router.replace(listOf(rules[1]),2);engine.forgetRule("A")} else engine.cancelRule("A")
            assertTrue(causes.first().cancelled)
            release.countDown();assertTrue(delivered.await(5,TimeUnit.SECONDS))
        } finally {
            release.countDown();subscription.close();engine.close();assertTrue(engine.awaitClosed(5000));host.close();assertTrue(registry.awaitClosed(5000))
        }
        assertEquals("normal completion must not cancel, but explicit stop/disable must",8,count.get())
    }
    @Test fun completedRulesCanReenterAndStopReachesAnEventInTransit()=transit(false)
    @Test fun disablingAParticipantStopsBothSidesOfTheFeedbackChain()=transit(true)

    @Test fun stoppingARunCancelsItsQueuedFeedbackAndWaitsForPhysicalExit() {
        val host=LocalRuntimeHost(null,ShellExecutor("/bin/sh"));val registry=host.variables
        registry.create(registry.global,"a",VariableKind.INT,0L);registry.create(registry.global,"b",VariableKind.INT,0L)
        val rules=listOf(rule("A","a","b"),rule("B","b","a"));val router=TriggerRouter();router.replace(rules,1)
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val cancelled=CountDownLatch(1);val count=AtomicInteger()
        val engine=RuleEngine("feedback-cancel",host=host,changed={if(it.status==RunStatus.CANCELLED)cancelled.countDown()},configureHandlers={ h ->
            h.register("owned.feedback",ActionHandler { n,_,t ->
                if(count.incrementAndGet()==8) {entered.countDown();release.await()}
                t.check();registry.modify(registry.global,(n.configuration.getValue("write") as JsonPrimitive).content,"Plus1",null)
                true
            },ConditionHandler{it==true})
        })
        rules.forEach(engine::prepareRule)
        val subscription=registry.occurrences.subscribe { o -> router.dispatch(o.event(0)) { r,e -> engine.enqueueVariableTrigger(r,e,o.feedback){true} } }
        try {
            registry.modify(registry.global,"a","Plus1",null);assertTrue(entered.await(15,TimeUnit.SECONDS))
            engine.cancel(engine.running().single())
            assertTrue(cancelled.await(5,TimeUnit.SECONDS))
        } finally {
            release.countDown();subscription.close();engine.close();assertTrue(engine.awaitClosed(5000));host.close();assertTrue(registry.awaitClosed(5000))
        }
        assertEquals(8,count.get())
    }
    @Test fun variableEventsWaitForSharedAdmissionAndResumeAfterPhysicalRelease() {
        val host = LocalRuntimeHost(null, ShellExecutor("/bin/sh"))
        val release = java.util.concurrent.Semaphore(0)
        val entered = CountDownLatch(2)
        val delivered = CountDownLatch(1)
        val variableStarted = AtomicInteger()
        val engine = RuleEngine("feedback-admission", host = host, changed = {
            if (it.ruleId == "variable-admission" && it.status == RunStatus.SUCCESS) delivered.countDown()
        }, configureHandlers = { handlers ->
            handlers.register("owned.hold", ActionHandler { _, _, _ ->
                entered.countDown(); release.acquireUninterruptibly(); true
            }, ConditionHandler { true })
            handlers.register("owned.feedback", ActionHandler { _, _, _ -> variableStarted.incrementAndGet(); true }, ConditionHandler { true })
        })
        try {
            val blockers = (0 until 32).map { RuleDefinition(id = "admission-$it", name = "Block $it", hook = null,
                actions = listOf(ScriptNode(provider = "owned.hold", timeoutMs = 30_000))) }
            blockers.forEach { engine.run(it) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(blockers.all { engine.isRuleRunning(it.id) })
            val variable = rule("variable-admission", "a", "b")
            val event = TriggerEvent(provider = VariableTriggers.ID, userId = 0,
                triggerIds = listOf("trigger-variable-admission"), values = mapOf("name" to JsonPrimitive("a")))
            assertTrue(engine.enqueueVariableTrigger(variable, event, VariableFeedback()) { true })
            assertEquals(0, variableStarted.get())
            release.release(32)
            assertTrue("release must wake a queued variable event without a timer", delivered.await(10, TimeUnit.SECONDS))
            assertEquals(1, variableStarted.get())
            assertEquals(0L, engine.dropped.get())
            assertTrue(engine.variableTriggerCounters().values.all { it == 0L })
        } finally {
            release.release(32); engine.close(); assertTrue(engine.awaitClosed(5000)); host.close()
        }
    }

    @Test fun closingBetweenReservationAndDispatchRetiresCancelledVariableWork() {
        val host=LocalRuntimeHost(null,ShellExecutor("/bin/sh"))
        val rule=rule("reserved","a","b")
        val engine=RuleEngine("reserved-close",host=host,configureHandlers={ h ->
            h.register("owned.feedback",ActionHandler { _,_,_ -> error("cancelled event must not execute") },ConditionHandler { false })
        })
        engine.prepareRule(rule)
        val checks=AtomicInteger();val reserved=CountDownLatch(1);val release=java.util.concurrent.Semaphore(0)
        val cause=VariableFeedback()
        try {
            val event=TriggerEvent(provider=VariableTriggers.ID,userId=0,triggerIds=listOf("trigger-reserved"),
                values=mapOf("name" to JsonPrimitive("a")))
            assertTrue(engine.enqueueVariableTrigger(rule,event,cause) {
                if(checks.incrementAndGet()==3) { reserved.countDown();release.acquireUninterruptibly() }
                !cause.cancelled
            })
            assertTrue(reserved.await(5,TimeUnit.SECONDS))
            assertTrue(engine.isRuleRunning(rule.id))
            cause.cancel();engine.close()
            assertFalse(engine.awaitClosed(25))
            release.release()
            assertTrue("cancelled reservation must trigger physical resource retirement",engine.awaitClosed(5000))
            assertFalse(engine.isRuleRunning(rule.id));assertTrue(engine.isIdleForReload())
            assertTrue(engine.records().isEmpty())
        } finally { release.release();engine.close();assertTrue(engine.awaitClosed(5000));host.close() }
    }

}
