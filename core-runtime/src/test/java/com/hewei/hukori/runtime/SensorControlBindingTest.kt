package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class SensorControlBindingTest {
    private class Access : SensorAccess {
        val events=mutableListOf<String>()
        val privacy=mutableMapOf<Pair<SensorCapabilities.Sensor,Int>,Boolean>()
        var active=true; var managed=false; var refuse=false; var failWrite=false; var uid=1012345
        override fun privacy(sensor:SensorCapabilities.Sensor,user:Int):Boolean { events+="read:$sensor:$user";return privacy[sensor to user] ?: false }
        override fun setPrivacy(sensor:SensorCapabilities.Sensor,user:Int,enabled:Boolean) { events+="set:$sensor:$user:$enabled";if(failWrite)throw IllegalStateException("submission unknown");if(!refuse)privacy[sensor to user]=enabled }
        override fun applicationUid(packageName:String,user:Int):Int { events+="uid:$packageName:$user";return uid }
        override fun uidActive(uid:Int):Boolean { events+="active:$uid";return active }
        override fun overrideUid(uid:Int,active:Boolean?) { events+="override:$uid:$active";this.active=active ?: managed }
    }
    private fun plan(kind:SensorCapabilities.Sensor,mode:String,vararg args:Pair<String,String>) = SensorCapabilities.parse(ScriptNode(
        provider="system.sensor.${kind.key}.$mode",configuration=(listOf("packageName" to "com.example.app").takeIf { kind==SensorCapabilities.Sensor.APP }.orEmpty()+args).associate { it.first to JsonPrimitive(it.second) }))
    @Test fun everyGroupReadsMatchesControlsAndReportsActualState() {
        for(sensor in SensorCapabilities.Sensor.entries) {
            val access=Access();val binding=SensorControlBinding(access,10)
            val initial=if(sensor==SensorCapabilities.Sensor.APP) "ACTIVE" else "OFF"
            val p=plan(sensor,"match","state" to initial)
            assertTrue(binding.matches(p,binding.read(p,RunToken())))
            val op=if(sensor==SensorCapabilities.Sensor.APP) "IDLE" else "ENABLE"
            val result=binding.execute(plan(sensor,"control","operation" to op),RunToken()) as Map<*,*>
            assertEquals("CONFIRMED",result["status"]);assertEquals(if(sensor==SensorCapabilities.Sensor.APP) "IDLE" else "ON",result["state"])
            assertEquals(if(sensor==SensorCapabilities.Sensor.ALL)null else 10,result["userId"])
            val read=binding.execute(plan(sensor,"read"),RunToken()) as Map<*,*>
            assertEquals("READ",read["status"]);assertEquals(result["state"],read["state"])
        }
    }
    @Test fun toggleReadsBeforeAndAfterButExplicitSetReadsOnlyAfter() {
        val access=Access();val binding=SensorControlBinding(access,10);val kind=SensorCapabilities.Sensor.MICROPHONE
        binding.execute(plan(kind,"control","operation" to "TOGGLE","user" to "SPECIFIC","userId" to "0"),RunToken())
        assertEquals(listOf("read:MICROPHONE:0","set:MICROPHONE:0:true","read:MICROPHONE:0"),access.events)
        access.events.clear();binding.execute(plan(kind,"control","operation" to "DISABLE"),RunToken())
        assertEquals(listOf("set:MICROPHONE:10:false","read:MICROPHONE:10"),access.events)
    }
    @Test fun resetDeletesOverrideEvenWhenManagedUidRemainsIdle() {
        val access=Access();val binding=SensorControlBinding(access,10);val kind=SensorCapabilities.Sensor.APP
        binding.execute(plan(kind,"control","operation" to "ACTIVE"),RunToken())
        val result=binding.execute(plan(kind,"control","operation" to "RESET"),RunToken()) as Map<*,*>
        assertEquals("IDLE",result["state"]);assertEquals("RESET",result["operation"])
        assertTrue(access.events.contains("override:1012345:null"))
    }
    @Test fun refusalUnknownSubmissionAndCancellationNeverRetry() {
        val access=Access();val binding=SensorControlBinding(access,10);val p=plan(SensorCapabilities.Sensor.CAMERA,"control")
        access.refuse=true
        assertThrows(CapabilityUnavailable::class.java) { binding.execute(p,RunToken()) };assertEquals(1,access.events.count { it.startsWith("set:") })
        access.events.clear();access.failWrite=true
        assertThrows(CapabilityUnavailable::class.java) { binding.execute(p,RunToken()) };assertEquals(1,access.events.size)
        access.events.clear()
        assertThrows(Exception::class.java) { binding.execute(p,RunToken().also { it.cancelled=true }) };assertTrue(access.events.isEmpty())
    }
    @Test fun rejectsSystemAndWrongUserUidsBeforeNativeCalls() {
        val access=Access();val binding=SensorControlBinding(access,10)
        for(uid in listOf(1000,1001000,12345,1099000)) {
            access.uid=uid;access.events.clear()
            assertThrows(CapabilityUnavailable::class.java) { binding.execute(plan(SensorCapabilities.Sensor.APP,"control"),RunToken()) }
            assertTrue(access.events.none { it.startsWith("override:") })
        }
    }
}
