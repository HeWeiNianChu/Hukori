package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SensorExecutionTest {
    @Test fun defaultAndRenamedOutputsReachTheRealEngine() {
        for (key in listOf("", "chosen")) {
            val done=CountDownLatch(1)
            var result:ExecutionRecord?=null
            RuleEngine("sensor-output",configureHandlers={ handlers ->
                handlers.register(SensorCapabilities.read(SensorCapabilities.Sensor.ALL),ActionHandler { _,_,_->
                    SensorSnapshot(SensorCapabilities.Sensor.ALL,null,null,null,"ON").result()
                },ConditionHandler { it as Boolean })
                handlers.register("test.sensor.consume",ActionHandler { _,bindings,_->
                    assertEquals("ON",(bindings[key.ifBlank { "sensorResult" }] as Map<*,*>)["state"])
                    true
                },ConditionHandler { it as Boolean })
            },changed={ if(it.status!=RunStatus.RUNNING) { result=it;done.countDown() } }).use { engine ->
                val rule=RuleDefinition(hook=null,actions=listOf(ScriptNode(provider=SensorCapabilities.read(SensorCapabilities.Sensor.ALL),outputKey=key),ScriptNode(provider="test.sensor.consume")))
                engine.prepareRule(rule);engine.run(rule)
                assertTrue(done.await(10,TimeUnit.SECONDS))
            }
            val record=requireNotNull(result)
            assertEquals(record.error,RunStatus.SUCCESS,record.status)
            assertEquals(setOf(key.ifBlank { "sensorResult" }),record.steps.first().output.keys)
            assertEquals("true",record.steps.last().output["result"])
        }
    }
    @Test fun blockedUidPreparationDoesNotBlockPrivacyAndCancellationRetainsInFlightOwner() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val closed=CountDownLatch(1);val writes=AtomicInteger()
        val access=object:SensorAccess {
            override fun prepare(sensor:SensorCapabilities.Sensor,user:Int,writing:Boolean) {
                if(sensor==SensorCapabilities.Sensor.APP) { entered.countDown();check(release.await(5,TimeUnit.SECONDS)) }
            }
            override fun privacy(sensor:SensorCapabilities.Sensor,user:Int)=false
            override fun setPrivacy(sensor:SensorCapabilities.Sensor,user:Int,enabled:Boolean) { writes.incrementAndGet() }
            override fun applicationUid(packageName:String,user:Int)=12345
            override fun uidActive(uid:Int)=true
            override fun overrideUid(uid:Int,active:Boolean?) { writes.incrementAndGet() }
            override fun close() { closed.countDown() }
        }
        val controller=SystemControlController(SystemControlBackend { _,user -> SensorControlBinding(access,user) },{0})
        val uid=controller.prepare(SystemControls.parse(ScriptNode(provider=SensorCapabilities.control(SensorCapabilities.Sensor.APP),configuration=mapOf("packageName" to kotlinx.serialization.json.JsonPrimitive("com.hewei.fixture")))))
        val privacy=controller.prepare(SystemControls.parse(ScriptNode(provider=SensorCapabilities.read(SensorCapabilities.Sensor.CAMERA))))
        try {
            val token=RunToken();val pending=uid.execute(emptyMap(),token) as PendingAction
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            val read=privacy.execute(emptyMap(),RunToken()) as PendingAction
            assertEquals("OFF",(read.future.get(5,TimeUnit.SECONDS) as Map<*,*>)["state"])
            token.cancelled=true;uid.close();assertTrue(pending.future.isCompletedExceptionally)
            assertEquals(1L,closed.count)
            release.countDown();assertTrue(closed.await(5,TimeUnit.SECONDS));assertEquals(0,writes.get())
        } finally {
            release.countDown();uid.close();privacy.close();controller.close();assertTrue(controller.awaitClosed(5000))
        }
    }
}
