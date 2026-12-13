package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TouchIdleTest {
    private fun fixture(time: String = "5000000000", source: String = "KEYBOARD | TOUCHSCREEN", display: Int = 0, id: Int = 7) = """
        |Input Reader State (Nums of device: 7):
        |  Device $id: touchscreen
        |    Sources: $source
        |      Viewport INTERNAL: displayId=$display, uniqueId=local:123, orientation=0
        |      Last Raw Touch:
        |        When: $time
        |        Read time: 5000000010
        |        Pointer Count: 0
        |      Last Cooked Touch:
        |        Pointer Count: 0
        |Input Dispatcher State:
        |  RecentQueue:
        |    age=1ms
    """.trimMargin()
    @Test fun parsesActualReaderHeadingNanosViewportAndReleaseWithNoPointers() {
        val records=RawTouchSnapshot.parse(fixture())
        assertEquals(listOf(RawTouchSnapshot.Record(7,0,5_000_000_000)),records)
        assertEquals(5999,RawTouchSnapshot.idleMillis(records,setOf(0),10999))
        assertEquals(records,RawTouchSnapshot.parse(fixture(source="0x00001103")))
        assertTrue(RawTouchSnapshot.parse(fixture(source="KEYBOARD")).isEmpty())
    }
    @Test fun usesLatestSelectedDeviceAndRejectsUnknownResetOrInconsistentClock() {
        val records=listOf(RawTouchSnapshot.Record(1,0,4_000_000_000),RawTouchSnapshot.Record(2,0,7_000_000_000),RawTouchSnapshot.Record(3,2,9_000_000_000))
        assertEquals(3000,RawTouchSnapshot.idleMillis(records,setOf(0),10000))
        assertEquals(1000,RawTouchSnapshot.idleMillis(records,setOf(0,2),10000))
        assertEquals(0,RawTouchSnapshot.idleMillis(records,setOf(2),9000))
        assertThrows(CapabilityUnavailable::class.java) { RawTouchSnapshot.idleMillis(records,setOf(3),10000) }
        assertThrows(CapabilityUnavailable::class.java) { RawTouchSnapshot.idleMillis(records,setOf(2),8000) }
        assertThrows(CapabilityUnavailable::class.java) { RawTouchSnapshot.idleMillis(records+RawTouchSnapshot.Record(4,null,9_000_000_000),setOf(0),10000) }
        listOf("0","-1","invalid").forEach { time -> assertThrows(CapabilityUnavailable::class.java) { RawTouchSnapshot.idleMillis(RawTouchSnapshot.parse(fixture(time)),setOf(0),10000) } }
        val missing=fixture().replace("Last Raw Touch:\n        When: 5000000000","Last Raw Touch: pointerCount=0")
        assertThrows(CapabilityUnavailable::class.java) { RawTouchSnapshot.idleMillis(RawTouchSnapshot.parse(missing),setOf(0),10000) }
        assertThrows(CapabilityUnavailable::class.java) { RawTouchSnapshot.idleMillis(records+RawTouchSnapshot.Record(4,0,0),setOf(0),10000) }
    }
    private fun handlers(reader: TouchIdleReader) = CapabilityHandlers().also { h -> DeviceRuntime({_,_-> error("unexpected instance access")},reader).register(h) }
    private fun condition(unit: DurationUnit=DurationUnit.SECONDS, comparison: DurationComparison=DurationComparison.EQ, threshold: Long=5) = ScriptNode(provider=DeviceCapabilities.TOUCH_MATCH,
        configuration=mapOf("unit" to JsonPrimitive(unit.name),"comparison" to JsonPrimitive(comparison.name),"threshold" to JsonPrimitive(threshold)))
    @Test fun floorBeforeAllComparisonsAndLongThresholdDoesNotOverflow() {
        var millis=0L;val handlers=handlers { _,_->millis }
        for(value in listOf(0L,4999,5000,5999,6000,Long.MAX_VALUE)) for(op in DurationComparison.entries) {
            millis=value
            val n=condition(comparison=op)
            assertEquals("$op at $value",op.matches(value/1000,5),handlers.prepare(n)!!.execute(emptyMap(),RunToken()))
        }
        millis=Long.MAX_VALUE
        assertEquals(true,handlers.prepare(condition(DurationUnit.MILLISECONDS,threshold=Long.MAX_VALUE))!!.execute(emptyMap(),RunToken()))
    }
    private fun await(engine:RuleEngine,id:String):ExecutionRecord {
        val limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(5)
        while(true) { val record=engine.executionRecords(listOf(id)).single();if(record.status!=RunStatus.RUNNING && engine.isIdleForReload())return record
            check(System.nanoTime()<limit);Thread.sleep(2) }
    }
    private fun host()=LocalRuntimeHost(null,ShellExecutor()).apply { update { it.copy(runtime=it.runtime.copy(scriptsEnabled=false,shellEnabled=false)) } }
    @Test fun nativeWorksWithAllScriptEnginesDisabledAndSharesOnlyConsecutiveConditions() {
        val reads=AtomicInteger();val native=DeviceRuntime({_,_->error("instances")},TouchIdleReader { _,token -> assertEquals(0,token.executionScope);reads.incrementAndGet();5999 })
        host().use { host -> RuleEngine("device-test",host=host,configureHandlers=native::register).use { engine ->
            val a=ScriptNode(provider=DeviceCapabilities.TOUCH_READ,outputKey="idle")
            val rule=RuleDefinition(hook=null,conditions=listOf(condition(),condition(DurationUnit.MILLISECONDS,DurationComparison.GT,5000)),actions=listOf(a,a.copy(id="second")))
            engine.prepareRule(rule)
            repeat(2) { val result=await(engine,engine.run(rule));assertEquals(result.error,RunStatus.SUCCESS,result.status);assertEquals("5999",result.steps.last().output["idle"]);assertEquals(4,result.steps.size) }
            assertEquals(6,reads.get()) // one per condition group + one for each action, on each execution
        } }
    }
    @Test fun unavailableNeverBecomesZeroOrMatchesThroughInversion() {
        val native=DeviceRuntime({_,_->error("instances")},TouchIdleReader { _,_->throw CapabilityUnavailable("no event") })
        RuleEngine("device-test",configureHandlers=native::register).use { engine ->
            for(invert in listOf(false,true)) {
                val result=await(engine,engine.run(RuleDefinition(hook=null,conditions=listOf(condition().copy(invert=invert)),actions=listOf(ScriptNode(source="throw 'must not execute'")))))
                assertEquals(RunStatus.UNAVAILABLE,result.status);assertEquals(RunStatus.UNAVAILABLE,result.steps.single().status)
            }
        }
    }
    @Test fun scriptBetweenNativeConditionsInvalidatesSamplingAndPreparedProviderParsesOnce() {
        val reads=AtomicInteger();val prepares=AtomicInteger()
        RuleEngine("device-test",configureHandlers={ h ->
            DeviceRuntime({_,_->error("instances")},TouchIdleReader { _,_->reads.incrementAndGet();5999 }).register(h)
            h.registerPrepared("test.prepared", { prepares.incrementAndGet();PreparedScript { _,_->true } },ConditionHandler { it==true })
        }).use { engine ->
            val rule=RuleDefinition(hook=null,conditions=listOf(condition(),ScriptNode(language=Language.MVEL,source="true"),condition()),actions=listOf(ScriptNode(provider="test.prepared")))
            engine.prepareRule(rule);engine.prepareRule(rule)
            repeat(2) { assertEquals(RunStatus.SUCCESS,await(engine,engine.run(rule)).status) }
            assertEquals(4,reads.get());assertEquals(1,prepares.get())
        }
    }
    @Test fun cancellationReachesNativeQueryWithoutPublishingOutput() {
        val started=CountDownLatch(1)
        val native=DeviceRuntime({_,_->error("instances")},TouchIdleReader { _,token -> started.countDown();while(true){token.check();Thread.yield()};@Suppress("UNREACHABLE_CODE") 0 })
        RuleEngine("device-test",configureHandlers=native::register).use { engine ->
            val id=engine.run(RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=DeviceCapabilities.TOUCH_READ))))
            assertTrue(started.await(3,TimeUnit.SECONDS));engine.cancel(id)
            val result=await(engine,id);assertEquals(RunStatus.CANCELLED,result.status);assertTrue(result.steps.none { it.output.isNotEmpty() })
        }
    }
}
