package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CapabilityRuntimeTest {
    @Test fun batteryThresholdAndAnyChangeShareOneExecutionWhileOldPlansStayIsolated() {
        val router = TriggerRouter()
        val any = TriggerSpec(DeviceTriggers.BATTERY_LEVEL)
        val below = any.copy(configuration = mapOf("change" to JsonPrimitive("FALLING"), "threshold" to JsonPrimitive("20")))
        val rule = RuleDefinition(id = "battery", enabled = true, hook = null, triggers = listOf(TriggerInstance(id = "any", spec = any), TriggerInstance(id = "low", spec = below)))
        router.replace(listOf(rule), 1)
        val oldPlan = router.plan
        val events = ArrayList<TriggerEvent>()
        fun event(old: Int, level: Int) = TriggerEvent(provider = any.provider, userId = 0, values = mapOf("oldLevel" to JsonPrimitive(old), "level" to JsonPrimitive(level)))
        router.dispatch(event(21, 19)) { _, e -> events += e }
        assertEquals(listOf("any", "low"), events.single().triggerIds)
        router.dispatch(event(19, 18)) { _, e -> events += e }
        assertEquals(listOf("any"), events.last().triggerIds)
        router.replace(emptyList(), 2)
        assertTrue(router.candidates(event(21, 19)).isEmpty())
        assertEquals(2, router.candidates(event(21, 19), oldPlan).size)
    }

    @Test fun oneOccurrenceRunsRuleOnceAndRetainsAllMatchingTriggerIds() {
        val router=TriggerRouter();val spec=TriggerSpec(Providers.AUTHENTICATION)
        val rule=RuleDefinition(id="r",enabled=true,hook=null,triggers=listOf(TriggerInstance(id="a",spec=spec),TriggerInstance(id="b",spec=spec)))
        router.replace(listOf(rule),1)
        val event=TriggerEvent(provider=Providers.AUTHENTICATION,userId=0,values=mapOf("method" to JsonPrimitive("PIN"),"result" to JsonPrimitive("FAILURE")))
        val seen=ArrayList<TriggerEvent>();router.dispatch(event){_,e->seen+=e}
        assertEquals(listOf("a","b"),seen.single().triggerIds)
        router.dispatch(event.copy(id="second-attempt")){_,e->seen+=e}
        assertEquals(2,seen.size)
        router.replace(listOf(rule.copy(enabled=false)),2);router.dispatch(event){_,e->seen+=e};assertEquals(2,seen.size)
    }
    @Test fun settingNullEmptyAndMatchingFiltersStayDistinct() {
        val router=TriggerRouter()
        val spec=TriggerSpec(Providers.SETTING,setting=SettingSpec(key="x",matchNew=true,newValue=""))
        val rule=RuleDefinition(enabled=true,hook=null,triggers=listOf(TriggerInstance(spec=spec)))
        router.replace(listOf(rule),1)
        fun event(value:JsonElement)=TriggerEvent(provider=Providers.SETTING,userId=0,values=mapOf("namespace" to JsonPrimitive("System"),"key" to JsonPrimitive("x"),"newValue" to value))
        assertEquals(1,router.candidates(event(JsonPrimitive(""))).size)
        assertTrue(router.candidates(event(JsonNull)).isEmpty())
    }
    @Test fun indexedRoutingIgnoresUnrelatedThousandRules() {
        val router=TriggerRouter();val rules=(0 until 1000).map{n->RuleDefinition(id="r$n",enabled=true,hook=null,triggers=listOf(TriggerInstance(spec=TriggerSpec(Providers.BROADCAST,broadcast=BroadcastSpec(setOf("action.$n"))))))}
        router.replace(rules,1)
        val event=TriggerEvent(provider=Providers.BROADCAST,userId=0,values=mapOf("action" to JsonPrimitive("action.42")))
        assertEquals("r42",router.candidates(event).single().rule.id)
        assertEquals(1000,router.plan.byKey.size)
    }
    @Test fun stateTriggerRoutingKeepsFiltersAndOneExecutionForMultipleMatches() {
        val spec = TriggerSpec(StateTriggers.WIFI_CONNECTION, configuration = mapOf("ssid" to JsonPrimitive("Home"), "state" to JsonPrimitive("OFF")))
        val rule = RuleDefinition(id = "wifi", enabled = true, hook = null, triggers = listOf(TriggerInstance(id = "any", spec = spec.copy(configuration = emptyMap())), TriggerInstance(id = "home", spec = spec)))
        val router = TriggerRouter(); router.replace(listOf(rule), 1)
        val event = TriggerEvent(provider = StateTriggers.WIFI_CONNECTION, userId = 0, values = mapOf("enabled" to JsonPrimitive(false), "ssid" to JsonPrimitive("Home")))
        val seen = ArrayList<TriggerEvent>(); router.dispatch(event) { _, value -> seen += value }
        assertEquals(listOf("any", "home"), seen.single().triggerIds)
        router.dispatch(event.copy(values = event.values + ("enabled" to JsonPrimitive(true)))) { _, value -> seen += value }
        assertEquals(listOf("any"), seen.last().triggerIds)
        router.replace(listOf(rule.copy(enabled = false)), 2)
        assertTrue(router.candidates(event).isEmpty())
    }
    @Test fun everyNewProviderUsesItsOwnIndexWithoutMatchingOtherStateFamilies() {
        val router = TriggerRouter()
        val rules = StateTriggers.ids.map { id -> RuleDefinition(id = id, enabled = true, hook = null, triggers = listOf(TriggerInstance(spec = TriggerSpec(id)))) }
        router.replace(rules, 1)
        StateTriggers.ids.forEach { id ->
            val event = TriggerEvent(provider = id, userId = 0, values = mapOf("enabled" to JsonPrimitive(true), "defaultDataSim" to JsonPrimitive(true), "level" to JsonPrimitive(3)))
            assertEquals(listOf(id), router.candidates(event).map { it.rule.id })
        }
    }
    @Test fun sharedProgramsRemainLiveUntilLastLeaseCloses() {
        val compiled=AtomicInteger();val closed=AtomicInteger()
        val pool=PreparedScriptPool(2048){_,_->compiled.incrementAndGet();object:PreparedScript{override fun execute(bindings:Map<String,Any?>,token:RunToken)=bindings["value"];override fun close(){closed.incrementAndGet()}}}
        val first=pool.acquire(Language.JS,"value");val second=pool.acquire(Language.JS,"value")
        assertEquals(1,compiled.get());first.close();assertEquals(0,closed.get())
        assertEquals("B",second.execute(mapOf("value" to "B"),RunToken()));second.close();assertEquals(1,closed.get());pool.close()
    }
    @Test fun occurrenceQueueDoesNotCoalesceAndCountsOverflow() {
        val start=CountDownLatch(1);val release=CountDownLatch(1);val done=CountDownLatch(3)
        val queue=OccurrenceQueue<Int>(2){start.countDown();release.await(5,TimeUnit.SECONDS);done.countDown()}
        try {assertTrue(queue.offer(1));assertTrue(start.await(5,TimeUnit.SECONDS));assertTrue(queue.offer(1));assertTrue(queue.offer(1));assertFalse(queue.offer(1));assertEquals(1,queue.overflow.get());release.countDown();assertTrue(done.await(5,TimeUnit.SECONDS))}
        finally{release.countDown();queue.close();assertTrue(queue.awaitClosed(1000))}
    }
}
