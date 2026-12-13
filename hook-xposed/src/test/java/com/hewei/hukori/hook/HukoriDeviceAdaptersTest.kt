package com.hewei.hukori.hook

import com.hewei.hukori.model.DeviceDisplay
import com.hewei.hukori.runtime.CapabilityUnavailable
import org.junit.Assert.*
import org.junit.Test

/** Production reflection adapters with owned receivers, suitable for both host JVM and owned ART. */
class HukoriDeviceAdaptersTest {
    open class Address { open fun getPhysicalDisplayId()=11L }
    class Stable:Address() { override fun getPhysicalDisplayId()=22L }
    class Old { @JvmField val mPhysicalDisplayId=33L }
    class BadAddress { fun getPhysicalDisplayId()="44";@JvmField val mPhysicalDisplayId=44L }
    class BooleanIds {
        var calls=0;var disabled=false
        fun getDisplayIds(includeDisabled:Boolean):IntArray { calls++;disabled=includeDisabled;return intArrayOf(0,7) }
        fun getDisplayIds():IntArray=error("boolean contract includes disabled panels")
    }
    class ArrayIds { var calls=0;fun getDisplayIds():IntArray { calls++;return intArrayOf(0) } }
    class LegacyIds { var uid=-1;fun getDisplayIdsInternal(uid:Int):IntArray { this.uid=uid;return intArrayOf(0,3) } }
    class WrongIds { fun getDisplayIds(includeDisabled:Boolean)=if(includeDisabled)"0" else "1" }
    @Test fun inheritedStableAndOldPhysicalAddressesUseTheirActualContracts() {
        val ids=HukoriPhysicalIds()
        assertEquals(11L,ids.read(Address()));assertEquals(22L,ids.read(Stable()));assertEquals(33L,ids.read(Old()))
        assertThrows(IllegalStateException::class.java) { ids.read(BadAddress()) }
        assertThrows(CapabilityUnavailable::class.java) { ids.read(Any()) }
    }
    @Test fun rawDisplayMappingChecksEveryTargetAndRejectsReusedMissingOrUnpreparedAddresses() {
        val ids=HukoriPhysicalIds().apply { read(Address());read(Stable()) }
        val targets=listOf(DeviceDisplay("physical:11","main",0,11,true,true),DeviceDisplay("physical:22","external",7,22,false,false))
        val current=mutableMapOf<Int,Any>(0 to Address(),7 to Stable())
        val queried=mutableListOf<Int>()
        ids.validateMapping(targets) { queried.add(it);current[it] }
        assertEquals(listOf(0,7),queried)
        current[7]=Address()
        assertThrows(CapabilityUnavailable::class.java) { ids.validateMapping(targets) { current[it] } }
        current.remove(7)
        assertThrows(CapabilityUnavailable::class.java) { ids.validateMapping(targets) { current[it] } }
        current[7]=Old()
        assertThrows(CapabilityUnavailable::class.java) { ids.validateMapping(targets) { current[it] } }
    }
    @Test fun enumerationPreparationSelectsSignaturesWithoutCallingThemAndRetainsParameterMeaning() {
        val modern=BooleanIds();val modernReader=HukoriDisplayIds(modern,{ error("unexpected legacy") }) { error("unexpected public") }
        assertEquals(0,modern.calls);assertArrayEquals(intArrayOf(0,7),modernReader.read());assertTrue(modern.disabled)
        val old=ArrayIds();val oldReader=HukoriDisplayIds(old,{ error("unexpected legacy") }) { error("unexpected public") }
        assertEquals(0,old.calls);assertArrayEquals(intArrayOf(0),oldReader.read())
        val legacy=LegacyIds();val legacyReader=HukoriDisplayIds(Any(),{ legacy }) { error("unexpected public") }
        assertEquals(-1,legacy.uid);assertArrayEquals(intArrayOf(0,3),legacyReader.read());assertEquals(1000,legacy.uid)
        assertArrayEquals(intArrayOf(9),HukoriDisplayIds(Any(),{ null }) { intArrayOf(9) }.read())
        assertThrows(IllegalStateException::class.java) { HukoriDisplayIds(WrongIds(),{ null }) { intArrayOf(9) } }
    }
    class Native { var calls=0;fun dump():String { calls++;return "snapshot:$calls" } }
    class NewInput { @JvmField val mNative=Native() }
    class OldInput {
        @JvmField var mPtr=73L
        companion object { @JvmStatic fun nativeDump(pointer:Long)="pointer:$pointer" }
    }
    class BothInput { @JvmField val mNative=Native();@JvmField val mPtr=73L }
    @Test fun nativeInputSelectsOneCompleteLayoutAndSamplesFreshWithoutOwningTheNativeObject() {
        val modern=NewInput();val read=HukoriRawInputDump(modern)
        assertEquals(0,modern.mNative.calls);assertEquals("snapshot:1",read.read());assertEquals("snapshot:2",read.read())
        val old=OldInput();val legacy=HukoriRawInputDump(old)
        assertEquals("pointer:73",legacy.read());old.mPtr=74;assertEquals("pointer:74",legacy.read())
        old.mPtr=0;assertThrows(IllegalStateException::class.java) { legacy.read() }
        assertThrows(IllegalStateException::class.java) { HukoriRawInputDump(BothInput()) }
        assertThrows(IllegalStateException::class.java) { HukoriRawInputDump(Any()) }
    }
    data class Event(val time:Long)
    class Detector { @JvmField var mCurrentMotionEvent:Event?=null }
    class Gestures { @JvmField var mGestureDetector:Detector?=Detector() }
    class Policy { @JvmField var mSystemGestures:Gestures?=Gestures() }
    class Info { var physical=1L }
    class Display { @JvmField var mDisplayPolicy:Policy?=Policy();@JvmField val mDisplayInfo=Info() }
    class Root { val displays=mutableMapOf(0 to Display(),2 to Display());fun getDisplayContent(id:Int):Display?=displays[id] }
    class Wms { @JvmField val mRoot=Root();@JvmField val mGlobalLock=Any() }
    @Test fun gestureAdapterBorrowsEventsAndCopiesOnlyTimeUnderTheWmsLock() {
        val wms=Wms();var reads=0
        val source=HukoriDispatchedTouch(wms,Event::class.java) { assertTrue(Thread.holdsLock(wms.mGlobalLock));reads++;(it as Event).time }
        assertEquals(0,reads)
        val detector=wms.mRoot.displays.getValue(0).mDisplayPolicy!!.mSystemGestures!!.mGestureDetector!!
        val event=Event(500);detector.mCurrentMotionEvent=event
        assertEquals(500L,source.latest(listOf(0,2)));assertSame(event,detector.mCurrentMotionEvent)
        detector.mCurrentMotionEvent=Event(700);assertEquals(700L,source.latest(listOf(0)))
        wms.mRoot.displays.getValue(2).mDisplayPolicy!!.mSystemGestures=null
        assertThrows(CapabilityUnavailable::class.java) { source.latest(listOf(0,2)) }
        assertThrows(CapabilityUnavailable::class.java) { source.latest(listOf(9)) }
        detector.mCurrentMotionEvent=null;assertThrows(CapabilityUnavailable::class.java) { source.latest(listOf(0)) }
    }
    @Test fun queuedTouchReadRejectsAReusedLogicalDisplayBeforeTheTopologyEventArrives() {
        val wms=Wms()
        val display=wms.mRoot.displays.getValue(0)
        display.mDisplayPolicy!!.mSystemGestures!!.mGestureDetector!!.mCurrentMotionEvent=Event(100)
        val source=HukoriDispatchedTouch(wms,Event::class.java,{ (it as Info).physical }) { (it as Event).time }
        assertEquals(100L,source.latest(listOf(0),listOf(1L)))
        display.mDisplayInfo.physical=2L
        assertThrows(CapabilityUnavailable::class.java) { source.latest(listOf(0),listOf(1L)) }
    }
}
