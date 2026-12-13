package com.hewei.hukori.hook

import com.hewei.hukori.runtime.*
import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

class HukoriInputContractsTest {
    class AcknowledgedInjector {
        var modes = mutableListOf<Int>()
        fun injectInputEvent(event: Event, mode: Int): Boolean { modes += mode; return true }
    }
    @Test fun chordRouteBindsWaitForResultWithoutChangingTheLegacyDefault() {
        val service = AcknowledgedInjector()
        val route = requireNotNull(HukoriInputContracts.prepare(target(service), Event::class.java, 0, { null }, { null }, mode = 1))
        assertTrue(route.send(Event())); assertEquals(listOf(1), service.modes)
        val legacy = requireNotNull(HukoriInputContracts.prepare(target(service), Event::class.java, 0, { null }, { null }))
        assertTrue(legacy.send(Event())); assertEquals(listOf(1,2), service.modes)
    }

    @Test fun ambiguousBinderFalseRetainsTheLastDownForReverseCleanupWithoutReplay() {
        val spec = KeyChordActionSpec(holdMs = "0")
        val attempts = CopyOnWriteArrayList<ChordKeyEvent>()
        val runtime = InputRuntime(object : InputPort {
            override fun open(spec: InputActionSpec, token: RunToken): InputSession = error("unexpected native input")
            override fun openChord(spec: KeyChordActionSpec, token: RunToken) = object : KeyChordSession {
                override fun uptimeMillis() = 1L
                override fun send(event: ChordKeyEvent): Boolean {
                    attempts += event
                    return HukoriInputContracts.chordAcknowledgement(!event.down || event.keyCode != spec.members.last().button.code)
                }
            }
        })
        try {
            val failure = assertThrows(ExecutionException::class.java) {
                runtime.execute(spec, RunToken()).future.get(3, TimeUnit.SECONDS)
            }
            assertEquals("UNKNOWN", (failure.cause as InputActionFailure).phase)
            assertEquals(listOf(true, true, false, false), attempts.map { it.down })
            assertEquals(spec.members.map { it.button.code } + spec.members.reversed().map { it.button.code }, attempts.map { it.keyCode })
        } finally { runtime.close(); assertTrue(runtime.awaitClosed(3000)) }
    }

    open class OldEvent
    class Event:OldEvent() {var screen=-1;fun setDisplayId(value:Int) {screen=value}}
    class ModernInjector(private val expectedMode:Int=2) {
        var calls=0;var accepted=true;var fail=false;var screen=-1
        fun injectInputEvent(event:Event,mode:Int):Boolean {assertEquals(expectedMode,mode);screen=event.screen;calls++;if(fail)error("submitted-unknown");return accepted}
    }
    class OldInjector(private val expectedMode:Int=2) {var calls=0;fun injectInputEvent(event:OldEvent,mode:Int):Boolean {assertEquals(expectedMode,mode);calls++;return true}}
    class LocalInjector(private val expectedMode:Int=2) {
        var screen=-1;var calls=0
        fun injectInputEvent(event:OldEvent,display:Int,mode:Int):Boolean {assertEquals(expectedMode,mode);screen=display;calls++;return true}
    }
    class WrongResult {fun injectInputEvent(event:Event,mode:Int)=Unit}
    private fun target(value:Any)=HukoriCallTarget(value,value.javaClass)
    @Test fun modernDisplayAndModeAreBoundBeforeInjectionAndFailuresNeverReplay() {
        val service=ModernInjector();var fallbacks=0
        val route=requireNotNull(HukoriInputContracts.prepare(target(service),Event::class.java,7,{error("unused")},{fallbacks++;null}))
        assertEquals(0,service.calls);assertTrue(route.send(Event()));assertEquals(7,service.screen)
        service.accepted=false;assertFalse(route.send(Event()))
        service.fail=true;assertEquals("submitted-unknown",assertThrows(IllegalStateException::class.java) {route.send(Event())}.message)
        assertEquals(3,service.calls);assertEquals(0,fallbacks)
    }
    @Test fun legacyDisplayComesBeforeModeAndDefaultOnlyCannotClaimAnotherDisplay() {
        val old=OldInjector();val local=LocalInjector()
        val route=requireNotNull(HukoriInputContracts.prepare(target(old),OldEvent::class.java,9,{target(local)},{error("unused")}))
        assertTrue(route.send(OldEvent()));assertEquals(9,local.screen);assertEquals(0,old.calls)
        assertNull(HukoriInputContracts.prepare(target(old),OldEvent::class.java,9,{null},{error("nondefault fallback") }))
        val default=requireNotNull(HukoriInputContracts.prepare(target(old),OldEvent::class.java,0,{null},{error("unused")}))
        assertTrue(default.send(OldEvent()));assertEquals(1,old.calls)
    }
    @Test fun mismatchedReturnCanOnlyChooseVerifiedFallbackBeforeSubmission() {
        val manager=ModernInjector()
        val route=requireNotNull(HukoriInputContracts.prepare(target(WrongResult()),Event::class.java,4,{null},{target(manager)}))
        assertEquals(0,manager.calls);assertTrue(route.send(Event()));assertEquals(4,manager.screen)
    }

    @Test fun gestureReplayBindsWaitForResultWithoutChangingTheLegacyInputDefault() {
        val modern=ModernInjector(1)
        val direct=requireNotNull(HukoriInputContracts.prepare(target(modern),Event::class.java,3,{error("unused")},{error("unused")},mode=1))
        assertTrue(direct.send(Event()));assertEquals(3,modern.screen)
        val local=LocalInjector(1)
        val legacy=requireNotNull(HukoriInputContracts.prepare(null,OldEvent::class.java,2,{target(local)},{error("unused")},mode=1))
        assertTrue(legacy.send(OldEvent()));assertEquals(2,local.screen)
        val manager=ModernInjector(1)
        assertTrue(requireNotNull(HukoriInputContracts.prepare(null,Event::class.java,4,{null},{target(manager)},mode=1)).send(Event()))
        assertEquals(4,manager.screen)
        val old=OldInjector(1)
        assertTrue(requireNotNull(HukoriInputContracts.prepare(target(old),OldEvent::class.java,0,{null},{null},mode=1)).send(OldEvent()))
        assertThrows(IllegalArgumentException::class.java) { HukoriInputContracts.prepare(null,Event::class.java,0,{null},{null},mode=0) }
        val unchanged=ModernInjector()
        assertTrue(requireNotNull(HukoriInputContracts.prepare(target(unchanged),Event::class.java,0,{null},{null})).send(Event()))
    }

    class View
    interface Connection
    class Editor:Connection
    open class Manager {@JvmField val mH=Any()}
    class OldManager:Manager() {
        @JvmField var mServedInputConnectionWrapper:OldWrapper?=null
        @JvmField var mServedView:View?=null
    }
    class MiddleManager:Manager() {@JvmField var mServedInputConnectionWrapper:MiddleWrapper?=null}
    class NewManager:Manager() {@JvmField var mServedInputConnection:NewWrapper?=null}
    open class Wrapper(private val editor:Connection) {
        var beforeRead:()->Unit={}
        fun getInputConnection():Connection {beforeRead();return editor}
    }
    class OldWrapper(@JvmField val mParentInputMethodManager:OldManager,editor:Connection):Wrapper(editor)
    class MiddleWrapper(@JvmField val mParentInputMethodManager:MiddleManager,view:View,editor:Connection):Wrapper(editor) {
        @JvmField var mServedView=WeakReference(view)
    }
    class NewWrapper(var view:View?,editor:Connection):Wrapper(editor) {fun getServedView():View?=view}
    class Ambiguous:Manager() {@JvmField var mServedInputConnection:Any?=null;@JvmField var mServedInputConnectionWrapper:Any?=null}
    private fun resolve(manager:Any)=HukoriServedConnection(manager,View::class.java,Connection::class.java)
    @Test fun capturedConnectionBindingValidatesOnWorkerWithoutUiCacheOrManagerLockInvocation() {
        val manager=NewManager();val view=View();val editor=Editor();val wrapper=NewWrapper(view,editor)
        manager.mServedInputConnection=wrapper
        wrapper.beforeRead={assertFalse(Thread.holdsLock(manager.mH))}
        val resolver=resolve(manager);val binding=requireNotNull(resolver.capture())
        val worker=java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            assertTrue(worker.submit<Boolean> {binding.isCurrent()}.get(2,TimeUnit.SECONDS))
            synchronized(manager.mH) {manager.mServedInputConnection=NewWrapper(view,editor)}
            assertFalse(worker.submit<Boolean> {binding.isCurrent()}.get(2,TimeUnit.SECONDS))
            val current=requireNotNull(resolver.capture())
            manager.mServedInputConnection!!.beforeRead={synchronized(manager.mH) {manager.mServedInputConnection=null}}
            assertFalse(worker.submit<Boolean> {current.isCurrent()}.get(2,TimeUnit.SECONDS))
        } finally {worker.shutdown();assertTrue(worker.awaitTermination(2,TimeUnit.SECONDS))}
    }
    @Test fun oldMiddleAndNewLayoutsBorrowOnlyPairedLiveConnectionOutsideManagerLock() {
        val view=View();val editor=Editor()
        val old=OldManager();val oldWrapper=OldWrapper(old,editor);old.mServedView=view;old.mServedInputConnectionWrapper=oldWrapper
        oldWrapper.beforeRead={assertFalse(Thread.holdsLock(old.mH))}
        val resolver=resolve(old);assertEquals(view to editor,resolver.current())
        oldWrapper.beforeRead={old.mServedView=View()};assertNull(resolver.current())
        val middle=MiddleManager();val middleWrapper=MiddleWrapper(middle,view,editor);middle.mServedInputConnectionWrapper=middleWrapper
        assertEquals(view to editor,resolve(middle).current())
        middle.mServedInputConnectionWrapper=MiddleWrapper(MiddleManager(),view,editor);assertNull(resolve(middle).current())
        val modern=NewManager();val wrapper=NewWrapper(view,editor);modern.mServedInputConnection=wrapper
        val current=resolve(modern);assertEquals(view to editor,current.current())
        wrapper.beforeRead={modern.mServedInputConnection=null};assertNull(current.current())
        assertThrows(CapabilityUnavailable::class.java) {resolve(Ambiguous())}
        current.clear()
    }
}
