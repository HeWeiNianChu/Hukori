package com.hewei.hukori.hook

import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class HukoriControlContractsTest {
    open class LegacyAudio {
        var calls=0;var values=listOf<Int>();var pkg="";var reject=false
        var current=4;var minimum=2;var maximum=10;var ringer=1;var mute=false
        fun setStreamVolume(stream:Int,index:Int,flags:Int,caller:String) {calls++;values=listOf(stream,index,flags);pkg=caller;if(reject)error("submitted-then-lost")}
        fun adjustStreamVolume(stream:Int,direction:Int,flags:Int,caller:String) {calls++;values=listOf(stream,direction,flags);pkg=caller}
        fun getStreamVolume(stream:Int)=current
        fun getStreamMinVolume(stream:Int)=minimum
        fun getStreamMaxVolume(stream:Int)=maximum
        fun isStreamMute(stream:Int)=mute
        fun getRingerModeExternal()=ringer
        fun isValidRingerMode(mode:Int)=mode in 0..2
        fun setRingerModeExternal(mode:Int,caller:String) {calls++;values=listOf(mode);pkg=caller}
    }
    class AttributedAudio:LegacyAudio() {
        var tag:String?="unset"
        fun setStreamVolumeWithAttribution(stream:Int,index:Int,flags:Int,pkg:String,tag:String?) {this.tag=tag;super.setStreamVolume(stream,index,flags,pkg)}
        fun adjustStreamVolumeWithAttribution(stream:Int,direction:Int,flags:Int,pkg:String,tag:String?) {this.tag=tag;super.adjustStreamVolume(stream,direction,flags,pkg)}
    }
    class Manager {
        var followed=0;var sets=0
        fun adjustVolume(direction:Int,flags:Int) {assertEquals(1,direction);assertEquals(1,flags);followed++}
        fun setStreamVolume(stream:Int,index:Int,flags:Int) {sets++}
        fun getStreamMaxVolume(stream:Int)=15
        fun getStreamVolume(stream:Int)=3
        fun isStreamMute(stream:Int)=false
    }
    private fun target(value:Any)=HukoriCallTarget(value,value.javaClass)
    @Test fun audioBindsOnlyRequiredOperationsAndKeepsIdentityAndOriginalErrors() {
        val audio=AttributedAudio();val manager=Manager();var managerLookups=0
        val methods=HukoriAudioMethods({target(audio)},{managerLookups++;target(manager)},"android",{"hukori"})
        assertEquals(4,methods.current.readInteger(3));assertFalse(methods.muted.truth(3));assertEquals(0,managerLookups)
        methods.set.integers(3,7,1);assertEquals(listOf(3,7,1),audio.values);assertEquals("hukori",audio.tag);assertEquals("android",audio.pkg)
        audio.reject=true
        assertEquals("submitted-then-lost",assertThrows(IllegalStateException::class.java) {methods.set.integers(3,8,0)}.message)
        assertEquals(2,audio.calls);assertEquals(0,manager.sets)
        methods.followSystem.integers(1,1);assertEquals(1,manager.followed)
        methods.setRinger(2);assertEquals(listOf(2),audio.values)
    }
    @Test fun legacyAndManagerRoutesArePreparedWithoutInvokingWrites() {
        val old=LegacyAudio();val manager=Manager()
        val legacy=HukoriAudioMethods({target(old)},{error("unused")},"android",{error("legacy has no attribution")})
        val set=legacy.set;assertEquals(0,old.calls);set.integers(4,5,0);assertEquals(1,old.calls)
        val generic=HukoriAudioMethods({null},{target(manager)},"android",{null})
        assertNull(generic.minimum);assertEquals(15,generic.maximum.readInteger(3));generic.set.integers(3,4,0);assertEquals(1,manager.sets)
    }
    open class VendorManager {
        @JvmField val mAmExt=Any()
        var writes=0;var reject=false
        fun setStreamVolume(stream:Int,index:Int,flags:Int) {writes++;if(reject)error("vendor-rejection")}
        fun adjustStreamVolume(stream:Int,direction:Int,flags:Int) {writes++}
        fun setRingerMode(mode:Int) {writes++}
        fun getStreamVolume(stream:Int)=30
        fun getStreamMinVolume(stream:Int)=10
        fun getStreamMaxVolume(stream:Int)=100
    }
    class InheritedVendorManager:VendorManager()
    class CachedManager {
        @JvmField val mVolCache=Any()
        @JvmField val mVolMinCache=Any()
        @JvmField val mVolMaxCache=Any()
        fun getStreamVolume(stream:Int)=5
        fun getStreamMinVolume(stream:Int)=1
        fun getStreamMaxVolume(stream:Int)=20
    }
    @Test fun vendorPolicyKeepsManagerScaleChecksAndNeverBypassesRejection() {
        val manager=InheritedVendorManager();val policy=HukoriAudioPolicy(manager.javaClass)
        var directLookups=0
        val methods=HukoriAudioMethods({directLookups++;target(LegacyAudio())},{target(manager)},"android",{null},policy::retainManager)
        val set=methods.set;assertEquals(0,manager.writes)
        assertEquals(30,methods.current.readInteger(3));assertEquals(10,methods.minimum!!.readInteger(3));assertEquals(100,methods.maximum.readInteger(3))
        set.integers(3,50,0);methods.adjust.integers(3,1,0);methods.setRinger(2);assertEquals(3,manager.writes)
        manager.reject=true
        assertEquals("vendor-rejection",assertThrows(IllegalStateException::class.java) {set.integers(3,60,0)}.message)
        assertEquals(4,manager.writes);assertEquals(0,directLookups)
        assertFalse(policy.retainManager("isStreamMute"));assertFalse(policy.retainManager("getRingerMode"))
    }
    @Test fun systemCachesAreRetainedPerReaderAndMissingRequiredManagerIsNotZeroFloor() {
        val manager=CachedManager();val policy=HukoriAudioPolicy(manager.javaClass)
        var directLookups=0
        val methods=HukoriAudioMethods({directLookups++;target(LegacyAudio())},{target(manager)},"android",{null},policy::retainManager)
        assertEquals(5,methods.current.readInteger(3));assertEquals(1,methods.minimum!!.readInteger(3));assertEquals(20,methods.maximum.readInteger(3))
        assertEquals(0,directLookups);assertFalse(policy.retainManager("setStreamVolume"))
        val incomplete=HukoriAudioMethods({directLookups++;target(LegacyAudio())},{target(Manager())},"android",{null},{true})
        assertThrows(CapabilityUnavailable::class.java) {incomplete.minimum}
        assertThrows(CapabilityUnavailable::class.java) {incomplete.adjust}
        assertEquals(0,directLookups)
        assertFalse(HukoriAudioPolicy(LegacyAudio::class.java).retainManager("getStreamVolume"))
    }
    @Test fun productionAudioPlansPreserveSixStreamsPercentNativeMuteAndCycles() {
        val audio=LegacyAudio();var vibrators=0
        val methods=HukoriAudioMethods({target(audio)},{error("unexpected fallback")},"android",{null})
        val controls=AudioControls(methods,{vibrators++;false})
        val streams=mapOf("MUSIC" to 3,"RING" to 2,"NOTIFICATION" to 5,"ALARM" to 4,"VOICE_CALL" to 0,"SYSTEM" to 1)
        for((name,id) in streams) {
            controls.execute(plan(SystemControls.VOLUME,"stream" to name,"unit" to "PERCENT","value" to "50"),RunToken())
            assertEquals(listOf(id,6,0),audio.values)
            controls.execute(plan(SystemControls.VOLUME,"stream" to name,"unit" to "INDEX","value" to "0"),RunToken())
            assertEquals(listOf(id,2,0),audio.values)
            val match=plan(SystemControls.VOLUME_MATCH,"stream" to name,"unit" to "PERCENT","value" to "25","compare" to "EQ")
            assertTrue(controls.matches(match,controls.read(match,RunToken())))
            val mute=plan(SystemControls.MUTE_MATCH,"stream" to name,"state" to "ON")
            assertFalse(controls.matches(mute,controls.read(mute,RunToken())))
        }
        for((operation,direction) in mapOf("ENABLE" to -100,"DISABLE" to 100,"TOGGLE" to 101)) {
            controls.execute(plan(SystemControls.MUTE,"operation" to operation),RunToken());assertEquals(listOf(3,direction,0),audio.values)
        }
        val before=audio.calls
        controls.execute(plan(SystemControls.ADJUST,"direction" to "DECREASE","steps" to "3","showUi" to "SHOW"),RunToken())
        assertEquals(before+3,audio.calls);assertEquals(listOf(3,-1,1),audio.values)
        controls.execute(plan(SystemControls.RINGER,"mode" to "NORMAL"),RunToken());assertEquals(listOf(2),audio.values);assertEquals(0,vibrators)
        controls.execute(plan(SystemControls.RINGER,"mode" to "CYCLE"),RunToken());assertEquals(1,vibrators)
    }
    @Test fun audioConditionsKeepUnknownSeparateFromFalseAndFixedVolumeRange() {
        val audio=LegacyAudio()
        val controls=AudioControls(HukoriAudioMethods({target(audio)},{error("not a fallback")},"android",{null}),{false})
        val volume=plan(SystemControls.VOLUME_MATCH,"unit" to "PERCENT","compare" to "EQ","value" to "0")
        audio.minimum=audio.maximum;audio.current=audio.maximum
        assertTrue(controls.matches(volume,controls.read(volume,RunToken())))
        audio.current=audio.maximum+1
        assertThrows(CapabilityUnavailable::class.java) {controls.read(volume,RunToken())}
        audio.minimum=audio.maximum+1
        assertThrows(CapabilityUnavailable::class.java) {controls.read(volume,RunToken())}
        for((name,value) in mapOf("SILENT" to 0,"VIBRATE" to 1,"NORMAL" to 2)) {
            audio.ringer=value
            val mode=plan(SystemControls.RINGER_MATCH,"mode" to name)
            assertTrue(controls.matches(mode,controls.read(mode,RunToken())))
        }
        audio.ringer=3
        assertThrows(CapabilityUnavailable::class.java) {controls.read(plan(SystemControls.RINGER_MATCH),RunToken())}
        audio.mute=true
        val mute=plan(SystemControls.MUTE_MATCH,"state" to "ON")
        assertTrue(controls.matches(mute,controls.read(mute,RunToken())))
        assertEquals(0,audio.calls)
    }
    class ReadDisplay {fun getBrightness(display:Int):Float {assertEquals(0,display);return .42f}}
    class WriteDisplay {var writes=0;fun setBrightness(display:Int,value:Float) {assertEquals(0,display);assertEquals(.5f,value);writes++}}
    @Test fun readAndWriteDoNotPrepareEachOtherAndCanUseDifferentVerifiedLayers() {
        val read=ReadDisplay();val write=WriteDisplay();var managers=0
        val methods=HukoriBrightnessMethods({target(read)},{managers++;target(write)},0)
        assertEquals(.42f,methods.read!!.decimal());assertEquals(0,managers)
        methods.write!!.decimal(.5f);assertEquals(1,write.writes);assertEquals(1,managers)
    }
    private fun plan(provider:String,vararg values:Pair<String,String>)=SystemControls.parse(ScriptNode(provider=provider,configuration=values.associate {it.first to JsonPrimitive(it.second)}))
    private class Display:HukoriDisplayPort {
        val prepared=ArrayList<Pair<Boolean,Boolean>>();val writes=ArrayList<Pair<String,Int>>()
        var reads=0;var brightness=40.0;var setting=1;var fail=false;var token:RunToken?=null
        override fun prepareBrightness(read:Boolean,write:Boolean) {prepared+=read to write}
        override fun brightness():Double {reads++;return brightness}
        override fun brightness(value:Double) {if(fail)error("write-unknown");brightness=value}
        override fun setting(key:String)=setting.also {reads++}
        override fun setting(key:String,value:Int) {writes+=key to value;token?.cancelled=true}
    }
    @Test fun brightnessOperationPreparationAndPartialCancellationRemainSeparate() {
        val port=Display();val controls=DisplayControls(port)
        controls.execute(plan(SystemControls.AUTO,"operation" to "ENABLE"),RunToken())
        assertTrue(port.prepared.isEmpty());assertEquals(0,port.reads)
        controls.execute(plan(SystemControls.BRIGHTNESS,"value" to "70","auto" to "KEEP"),RunToken())
        assertEquals(listOf(false to true),port.prepared);assertEquals(0,port.reads);assertEquals(70.0,port.brightness,0.0)
        controls.read(plan(SystemControls.BRIGHTNESS_MATCH),RunToken());assertEquals(true to false,port.prepared.last())
        val token=RunToken();port.token=token
        assertThrows(java.util.concurrent.CancellationException::class.java) {controls.execute(plan(SystemControls.BRIGHTNESS,"value" to "20"),token)}
        assertEquals(70.0,port.brightness,0.0);assertEquals(2,port.writes.size)
    }
    @Test fun brightnessDoesNotTurnUnknownIntoZeroOrFalse() {
        for(value in listOf(Double.NaN,Double.POSITIVE_INFINITY,-.1,1.1))assertThrows(CapabilityUnavailable::class.java) {HukoriBrightnessScale.percent(value)}
        assertEquals(50.0,HukoriBrightnessScale.percent(.5),0.0)
        val controls=DisplayControls(Display());assertFalse(controls.matches(plan(SystemControls.BRIGHTNESS_MATCH,"value" to "90"),40.0))
    }
    @Test fun autoBrightnessReadsOnlyWhenNeededAndDoesNotRequireBrightnessMethods() {
        val port=Display();val controls=DisplayControls(port)
        for(operation in listOf("ENABLE","DISABLE"))controls.execute(plan(SystemControls.AUTO,"operation" to operation),RunToken())
        assertEquals(listOf(1,0),port.writes.map {it.second});assertEquals(0,port.reads)
        controls.execute(plan(SystemControls.AUTO,"operation" to "TOGGLE"),RunToken())
        assertEquals(0,port.writes.last().second);assertEquals(1,port.reads)
        val match=plan(SystemControls.AUTO_MATCH,"state" to "ON")
        assertTrue(controls.matches(match,controls.read(match,RunToken())))
        port.setting=0;assertFalse(controls.matches(match,controls.read(match,RunToken())))
        port.setting=-1;assertThrows(CapabilityUnavailable::class.java) {controls.read(match,RunToken())}
        assertTrue(port.prepared.isEmpty())
    }
    @Test fun displayIncrementAndTimeoutShareSettingsWithoutPreparingUnrelatedBrightnessCalls() {
        val port=Display();val controls=DisplayControls(port)
        controls.execute(plan(SystemControls.BRIGHTNESS,"operation" to "INCREASE","value" to "80","auto" to "KEEP"),RunToken())
        assertEquals(100.0,port.brightness,0.0);assertEquals(listOf(true to true),port.prepared)
        port.prepared.clear()
        controls.execute(plan(SystemControls.TIMEOUT,"seconds" to "30"),RunToken())
        assertEquals(30000,port.writes.last().second);assertTrue(port.prepared.isEmpty())
        assertEquals(.001,controls.read(plan(SystemControls.TIMEOUT_MATCH),RunToken()) as Double,0.0)
        port.fail=true
        assertEquals("write-unknown",assertThrows(IllegalStateException::class.java) {controls.execute(plan(SystemControls.BRIGHTNESS,"value" to "20","auto" to "KEEP"),RunToken())}.message)
        assertEquals(100.0,port.brightness,0.0)
    }
}
