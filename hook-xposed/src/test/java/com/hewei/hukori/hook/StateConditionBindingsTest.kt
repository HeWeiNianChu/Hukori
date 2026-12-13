package com.hewei.hukori.hook

import android.content.pm.ApplicationInfo
import com.hewei.hukori.model.InputReferences
import com.hewei.hukori.model.ScriptNode
import com.hewei.hukori.model.StateConditions
import com.hewei.hukori.runtime.CapabilityUnavailable
import com.hewei.hukori.runtime.ObservedCondition
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[33], manifest=Config.NONE)
class StateConditionBindingsTest {
    private class Health(@JvmField var batteryLevel:Int=73, @JvmField var batteryStatus:Int=2, @JvmField var batteryPresent:Boolean=true)
    private class Battery(@JvmField val mLock:Any=Any(), @JvmField var mHealthInfo:Health?=Health())
    private class LegacyBattery(@JvmField val mLock:Any=Any(), @JvmField var mBatteryProps:Health?=Health())
    private class Precise(private val front:Int=0, private val back:Int=0) {
        fun getForegroundCallState()=front
        fun getBackgroundCallState()=back
    }
    private class Registry(@JvmField val mRecords:ArrayList<Any> = ArrayList(), @JvmField var mPreciseCallState:Array<Precise?> = arrayOf(Precise()), @JvmField var mCallState:IntArray=intArrayOf(0))
    private class LegacyRegistry(@JvmField val mRecords:ArrayList<Any> = ArrayList(),
        @JvmField var mPreciseCallState:Precise? = Precise(), @JvmField var mCallState:IntArray=intArrayOf(0,0))
    private class CurrentRegistry(@JvmField val mRecords:ArrayList<Any> = ArrayList(),
        @JvmField var mPreciseCallState:Array<Precise?> = arrayOf(Precise(-1,-1)),
        @JvmField var mCallState:IntArray=intArrayOf(0),
        @JvmField var mForegroundCallState:IntArray=intArrayOf(0), @JvmField var mBackgroundCallState:IntArray=intArrayOf(0))
    private class Window(@JvmField var mOwnerUid:Int=10001, var shown:Boolean=true) { fun isVisible()=shown }
    private class Display(@JvmField var mInputMethodWindow:Window?=Window())
    private class Root(var display:Display?=Display()) { fun getDisplayContent(id:Int):Display? { check(id==0); return display } }
    private class Wm(@JvmField val mGlobalLock:Any=Any(), @JvmField val mRoot:Root=Root())
    private class GetterWindow(var owner:Int=10001, var shown:Boolean=true) { fun getOwningUid()=owner; fun isVisible()=shown }
    private class GetterDisplay(@JvmField var mInputMethodWindow:GetterWindow?=GetterWindow())
    private class GetterRoot(var display:GetterDisplay?=GetterDisplay()) { fun getDisplayContent(id:Int):GetterDisplay? { check(id==0);return display } }
    private class GetterWm(@JvmField val mGlobalLock:Any=Any(), @JvmField val mRoot:GetterRoot=GetterRoot())
    private class NewWindow(@JvmField var mShowUserId:Int=10, @JvmField val mOwnerUid:Int=10001, var shown:Boolean=true) { fun isVisible()=shown }
    private class NewDisplay(var window:NewWindow?=NewWindow()) { fun getImeWindow()=window }
    private class NewRoot(var display:NewDisplay?=NewDisplay()) { fun getDisplayContent(id:Int):NewDisplay? { check(id==0);return display } }
    private class NewWm(@JvmField val mGlobalLock:Any=Any(), @JvmField val mRoot:NewRoot=NewRoot())
    @Test fun batteryBothHealthLayoutsReadCurrentValuesAndRejectMissingHealth() {
        val owner=Battery();val reader=BatteryStateReader(owner,"mHealthInfo")
        assertEquals(73,reader.read().level);owner.mHealthInfo!!.batteryLevel=17;assertEquals(17,reader.read().level)
        assertEquals(73,BatteryStateReader(LegacyBattery(),"mBatteryProps").read().level)
        owner.mHealthInfo=null;assertThrows(CapabilityUnavailable::class.java) { reader.read() }
    }
    @Test fun registryReadsAllSimsAndRetainsCallWaitingInformation() {
        val registry=Registry(mPreciseCallState=arrayOf(Precise(),Precise(1)),mCallState=intArrayOf(0,1))
        val reader=PhoneCallStateReader(registry,Precise::class.java)
        assertTrue(reader.read());registry.mPreciseCallState[1]=Precise(0,2);assertTrue(reader.read())
        registry.mPreciseCallState[1]=Precise();assertFalse(reader.read())
        registry.mPreciseCallState[1]=null;assertThrows(CapabilityUnavailable::class.java) { reader.read() }
        registry.mCallState=intArrayOf(0);assertThrows(CapabilityUnavailable::class.java) { reader.read() }
    }
    @Test fun initializedInternalCallArraysAvoidUnknownPublicSnapshotAtStartup() {
        val registry=CurrentRegistry();val reader=PhoneCallStateReader(registry,Precise::class.java)
        assertFalse(reader.read())
        registry.mBackgroundCallState[0]=2;registry.mCallState[0]=1;assertTrue(reader.read())
        registry.mForegroundCallState[0]=-1;registry.mBackgroundCallState[0]=-1
        assertThrows(CapabilityUnavailable::class.java) { reader.read() }
    }
    @Test fun legacyRegistryCombinesGlobalPreciseStateAndAllSimCoarseStates() {
        val registry=LegacyRegistry();val reader=PhoneCallStateReader(registry,Precise::class.java)
        assertFalse(reader.read())
        registry.mCallState[1]=2;assertTrue(reader.read())
        registry.mCallState[1]=1;assertFalse(reader.read())
        registry.mPreciseCallState=Precise(0,2);assertTrue(reader.read())
        registry.mCallState[0]=7
        assertThrows(CapabilityUnavailable::class.java) { reader.read() }
    }
    @Test fun legacyRegistryMissingPreciseStateIsUnavailableUnlessAnySimIsOffhook() {
        val registry=LegacyRegistry(mPreciseCallState=null)
        val reader=PhoneCallStateReader(registry,Precise::class.java)
        for (coarse in listOf(intArrayOf(0,0), intArrayOf(0,1), intArrayOf(1,0))) {
            registry.mCallState=coarse
            assertThrows(CapabilityUnavailable::class.java) { reader.read() }
        }
        for (coarse in listOf(intArrayOf(2,0), intArrayOf(0,2), intArrayOf(1,2))) {
            registry.mCallState=coarse
            assertTrue(reader.read())
        }
        registry.mCallState=intArrayOf(0,0)
        registry.mPreciseCallState=Precise()
        assertFalse(reader.read())
    }
    @Test fun legacyRegistryUnknownPreciseValuesAreNotIdleAndKnownOffhookStillWins() {
        val registry=LegacyRegistry()
        val reader=PhoneCallStateReader(registry,Precise::class.java)
        for (unknown in listOf(-1, Int.MIN_VALUE, 9, Int.MAX_VALUE)) {
            for (precise in listOf(Precise(unknown,0), Precise(0,unknown), Precise(unknown,unknown))) {
                registry.mPreciseCallState=precise
                for (coarse in listOf(intArrayOf(0,0), intArrayOf(0,1), intArrayOf(1,0))) {
                    registry.mCallState=coarse
                    assertThrows(CapabilityUnavailable::class.java) { reader.read() }
                }
                registry.mCallState=intArrayOf(0,2)
                assertTrue(reader.read())
            }
        }
    }
    @Test fun legacyRegistryKnownPreciseStatesPreserveActiveAndWaitingSemantics() {
        val registry=LegacyRegistry(mCallState=intArrayOf(0,1))
        val reader=PhoneCallStateReader(registry,Precise::class.java)
        for (foreground in 0..8) for (background in 0..8) {
            registry.mPreciseCallState=Precise(foreground,background)
            assertEquals(foreground in 1..4 || background in 1..4, reader.read())
        }
        registry.mPreciseCallState=Precise(-1,2)
        assertTrue(reader.read())
        registry.mPreciseCallState=Precise(1,-1)
        assertTrue(reader.read())
    }
    @Test fun imeUsesActualVisibilityNotWindowHeightFocusOrAnotherUser() {
        val wm=Wm();val reader=ImeVisibilityReader(wm,Display::class.java,Window::class.java,0)
        assertTrue(reader.read()) // fixture intentionally has no size: floating IME remains visible
        wm.mRoot.display!!.mInputMethodWindow!!.shown=false;assertFalse(reader.read())
        wm.mRoot.display!!.mInputMethodWindow=Window(mOwnerUid=1010001);assertFalse(reader.read())
        wm.mRoot.display!!.mInputMethodWindow=null;assertFalse(reader.read())
        wm.mRoot.display=null;assertThrows(CapabilityUnavailable::class.java) { reader.read() }
    }
    @Test fun imeRejectsNegativeOwnerUidBeforeUserConversionOrFiltering() {
        val wm=Wm();val getter=GetterWm()
        for(user in listOf(0,10)) {
            val fieldReader=ImeVisibilityReader(wm,Display::class.java,Window::class.java,user)
            val getterReader=ImeVisibilityReader(getter,GetterDisplay::class.java,GetterWindow::class.java,user)
            for(uid in listOf(Int.MIN_VALUE,-100001,-100000,-99999,-1)) {
                wm.mRoot.display!!.mInputMethodWindow!!.mOwnerUid=uid
                getter.mRoot.display!!.mInputMethodWindow!!.owner=uid
                assertThrows(CapabilityUnavailable::class.java) { fieldReader.read() }
                assertThrows(CapabilityUnavailable::class.java) { getterReader.read() }
            }
        }
        getter.mRoot.display!!.mInputMethodWindow!!.owner=1010001
        assertTrue(ImeVisibilityReader(getter,GetterDisplay::class.java,GetterWindow::class.java,10).read())
        assertFalse(ImeVisibilityReader(getter,GetterDisplay::class.java,GetterWindow::class.java,0).read())
    }
    @Test fun imeRejectsUnknownShownUserBeforeFiltering() {
        val wm=NewWm()
        wm.mRoot.display!!.window!!.mShowUserId=-1
        for(user in listOf(0,10)) {
            assertThrows(CapabilityUnavailable::class.java) {
                ImeVisibilityReader(wm,NewDisplay::class.java,NewWindow::class.java,user).read()
            }
        }
    }
    @Test fun getterLayoutUsesExplicitShownUserInsteadOfProcessUid() {
        val wm=NewWm()
        assertTrue(ImeVisibilityReader(wm,NewDisplay::class.java,NewWindow::class.java,10).read())
        assertFalse(ImeVisibilityReader(wm,NewDisplay::class.java,NewWindow::class.java,0).read())
        wm.mRoot.display!!.window!!.shown=false
        assertFalse(ImeVisibilityReader(wm,NewDisplay::class.java,NewWindow::class.java,10).read())
    }
    private val references=object:InputReferences.Source {
        override fun names(kind:InputReferences.Kind)=emptyList<String>()
        override fun get(kind:InputReferences.Kind,name:String):InputReferences.Value?=null
    }
    private fun imeMatch(sample:ObservedCondition)=sample.matches(ScriptNode(provider=StateConditions.IME),references)
    @Test fun waitingImeTracksDisplayedUserAndRetainsTheOriginalTriggerFilter() {
        val wm=NewWm();val reader=ImeVisibilityReader(wm,NewDisplay::class.java,NewWindow::class.java,10)
        val bus=WaitStateBus();val seen=mutableListOf<ObservedCondition>()
        bus.subscribe(WaitStateBus.key(10,"ime"),callback=seen::add).use { lease ->
            val route=ImeObservationRoute(10,{10},bus,reader::read)
            val capture=requireNotNull(route.capture(0,wm.mRoot.display!!.window!!.mOwnerUid/100000))
            assertFalse(capture.trigger) // The owner-based ordinary event remains excluded.
            route.publish(capture)
            wm.mRoot.display!!.window!!.shown=false
            route.publish(requireNotNull(route.capture(0,0)))
            assertTrue(imeMatch(lease.initial.join())) // Retained before the next transition.
            assertEquals(1,seen.size);assertFalse(imeMatch(seen.single()))
            assertTrue(requireNotNull(route.capture(0,10)).trigger)
            assertNull(route.capture(1,0))
        }
    }
    @Test fun imeWaitRejectsOldUserAndUnsubscribedCallbacksBeforeReading() {
        var selected=10;var reads=0
        val bus=WaitStateBus();val key=WaitStateBus.key(10,"ime")
        val lease=bus.subscribe(key) { fail("late sample") }
        val route=ImeObservationRoute(10,{selected},bus) { reads++;true }
        val capture=requireNotNull(route.capture(0,0))
        selected=0;route.publish(capture)
        assertEquals(0,reads)
        assertNull(requireNotNull(route.capture(0,0)).waitKey)
        selected=10;lease.close();route.publish(capture)
        assertEquals(0,reads);assertNull(route.capture(0,0))
    }
    @Test fun imeWindowRemovalAndReadFailureReachTheWaitingSource() {
        val wm=NewWm();val reader=ImeVisibilityReader(wm,NewDisplay::class.java,NewWindow::class.java,10)
        val bus=WaitStateBus();val failures=mutableListOf<Throwable>()
        bus.subscribe(WaitStateBus.key(10,"ime"),failures::add) { fail("unexpected transition") }.use { lease ->
            val route=ImeObservationRoute(10,{10},bus,reader::read)
            wm.mRoot.display!!.window=null
            route.publish(requireNotNull(route.capture(0,null)))
            assertFalse(imeMatch(lease.initial.join()))
            wm.mRoot.display=null
            route.publish(requireNotNull(route.capture(0,null)))
            assertTrue(failures.single() is CapabilityUnavailable)
        }
    }
    private class DisplayInfo(@JvmField var state:Int=2, @JvmField var committedState:Int=1)
    private class LegacyDisplayInfo(@JvmField var state:Int=2)
    @Test fun screenReaderPrefersCommittedPowerAndKeepsUnknownExplicit() {
        val info=DisplayInfo();val reader=DisplayStateReader(DisplayInfo::class.java)
        assertEquals(1,reader.read(info)) // requested ON is not committed ON
        info.committedState=2;assertEquals(2,reader.read(info))
        info.state=1;assertEquals(2,reader.read(info)) // transition has not completed yet
        info.committedState=0;assertEquals(0,reader.read(info))
        assertEquals(2,DisplayStateReader(LegacyDisplayInfo::class.java).read(LegacyDisplayInfo()))
    }
    @Test fun applicationMustBeInstalledAndEnabledButMayBeStopped() {
        assertFalse(StateConditionBindings.installedEnabled(null))
        val info=ApplicationInfo().apply { flags=ApplicationInfo.FLAG_INSTALLED or ApplicationInfo.FLAG_STOPPED;enabled=true }
        assertTrue(StateConditionBindings.installedEnabled(info))
        info.enabled=false;assertFalse(StateConditionBindings.installedEnabled(info))
        info.enabled=true;info.flags=0;assertFalse(StateConditionBindings.installedEnabled(info))
    }
}
