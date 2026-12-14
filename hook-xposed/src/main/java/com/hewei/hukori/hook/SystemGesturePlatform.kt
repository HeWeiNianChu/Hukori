package com.hewei.hukori.hook

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.*
import android.view.*
import com.hewei.hukori.dialog.HukoriGestureOverlay
import com.hewei.hukori.ipc.HukoriWindowFactory
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Direct WMS listener registration. No InputFilter replacement, accessibility service or new Hook. */
internal class SystemGesturePlatform(private val context:Context,private val loader:ClassLoader,
    private val ui:Handler,private val windows:HukoriWindowFactory,private val composeStarting:()->Unit,
    private val appearance:()->AppearancePreferences={ AppearancePreferences() }) : GesturePlatform {
    private val displays=context.getSystemService(DisplayManager::class.java)
    private val events=SystemInputEvents(context,loader)
    private val owners=ConcurrentHashMap.newKeySet<AutoCloseable>()
    // Reflection only in preparation. Failed discovery can be retried by a later explicit request.
    @Volatile private var cached:HukoriPointerListenerCalls?=null
    @Volatile private var closed=false
    override fun nowMs()=SystemClock.uptimeMillis()
    override fun isIdle()=owners.isEmpty()
    override fun ensureAvailable() { check(!closed) { "手势后端已关闭" }; binding() }
    private fun binding():HukoriPointerListenerCalls {
        cached?.let{return it}
        val binder=Class.forName("android.os.ServiceManager",false,loader).getMethod("getService",String::class.java).invoke(null,"window")
            ?: throw CapabilityUnavailable("窗口服务未就绪")
        val wms=Class.forName("com.android.server.wm.WindowManagerService",false,loader)
        require(wms.isInstance(binder)){"指针监听必须在窗口服务所在进程准备"}
        for(name in listOf("android.view.WindowManagerPolicyConstants\$PointerEventListener","android.view.WindowManagerPolicy\$PointerEventListener")) {
            val type=try{Class.forName(name,false,loader)}catch(_:ClassNotFoundException){continue}
            if(!type.isInterface || HukoriMethodContracts.inherited(type,"onPointerEvent",Void.TYPE,MotionEvent::class.java)==null)continue
            HukoriPointerListenerCalls.resolve(binder,wms,type) { Class.forName(it,false,loader) }?.let {
                cached=it;return it
            }
        }
        throw CapabilityUnavailable("未找到具有完整注册/注销契约的系统指针监听接口")
    }
    private fun geometry(display:Int):GestureGeometry {
        val d=displays.getDisplay(display) ?: throw CapabilityUnavailable("目标显示屏不存在")
        check(d.isValid){"目标显示屏已移除"};val point=Point();d.getRealSize(point)
        return GestureGeometry(point.x,point.y,d.rotation).also{it.validate()}
    }
    private inner class PointerWatch(val display:Int,private val changed:(GestureGeometry)->Unit,
        private val motion:(MotionEvent)->Unit,private val failed:(Throwable)->Unit):AutoCloseable {
        private val binding=binding()
        private val registration=binding.forDisplay(display)
        private val accepting=AtomicBoolean()
        private val removed=AtomicBoolean()
        private var registered=false;private var displayRegistered=false
        @Volatile var current=geometry(display);private set
        private val listener=Proxy.newProxyInstance(binding.listener.classLoader,arrayOf(binding.listener)) { proxy,method,args ->
            when(method.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy===args?.firstOrNull()
                "toString" -> "HukoriPointerListener"
                "onPointerEvent" -> {
                    // System-owned MotionEvent is borrowed. Never retain or recycle it, and never throw.
                    if(accepting.get())try { (args?.firstOrNull() as? MotionEvent)?.let(motion) }
                    catch(t:Throwable){accepting.set(false);runCatching{failed(t)}}
                    null
                }
                else -> null
            }
        }
        private val displayListener=object:DisplayManager.DisplayListener {
            override fun onDisplayAdded(id:Int) {}
            override fun onDisplayRemoved(id:Int){if(id==display){removed.set(true);accepting.set(false);runCatching{failed(IllegalStateException("DISPLAY_REMOVED"))}}}
            override fun onDisplayChanged(id:Int){if(id==display && accepting.get())try {
                val value=geometry(id);if(value!=current){current=value;changed(value)}
            } catch(t:Throwable){accepting.set(false);runCatching{failed(t)}}}
        }
        fun start() {
            owners+=this
            displayRegistered=true;displays.registerDisplayListener(displayListener,ui)
            // Track attempted registration as owned too: exceptions can occur after a side effect.
            registered=true
            registration.add(listener)
            current=geometry(display) // WMS silently ignores a nonexistent display; never report it ready.
            check(!removed.get()) { "DISPLAY_REMOVED" }
            accepting.set(true)
            if(removed.get()){accepting.set(false);error("DISPLAY_REMOVED")}
        }
        override fun close() {
            accepting.set(false);var failure:Throwable?=null
            try{if(registered){registration.remove(listener);registered=false}}catch(t:Throwable){failure=t}
            try{if(displayRegistered){displays.unregisterDisplayListener(displayListener);displayRegistered=false}}catch(t:Throwable){if(failure==null)failure=t else failure!!.addSuppressed(t)}
            if(!registered && !displayRegistered)owners.remove(this)
            failure?.let{throw it}
        }
    }
    private fun physical(event:MotionEvent)=event.deviceId>=0 &&
        (event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) || event.isFromSource(InputDevice.SOURCE_STYLUS))
    override fun openRecording(user:Int,spec:GestureSpec,armed:Boolean,sink:GestureCaptureSink):GestureRecordingSession {
        check(!closed);var drop=false
        val overlay=HukoriGestureOverlay(ui,windows,composeStarting,user,spec,armed,sink::begin,{sink.stop(it)},sink::failure,appearance())
        lateinit var watch:PointerWatch
        watch=PointerWatch(spec.displayId,sink::boundary,{event->
            if(physical(event)) {
                val phase=event.actionMasked
                if(phase==MotionEvent.ACTION_DOWN)drop=false
                if((phase==MotionEvent.ACTION_DOWN || phase==MotionEvent.ACTION_POINTER_DOWN) && overlay.excludes(event.getX(event.actionIndex),event.getY(event.actionIndex))) {
                    drop=true;sink.boundary(watch.current)
                }
                if(!drop && (phase in 0..3 || phase==5 || phase==6)) {
                    val data=snapshot(event);sink.motion(data,watch.current);if(spec.showTrace)overlay.trace(data)
                }
                if(phase==1 || phase==3)drop=false
            }
        },sink::failure)
        val owned=object:GestureRecordingSession {
            override fun recording()=overlay.recording()
            override fun close() {
                var failure:Throwable?=null
                try{watch.close()}catch(t:Throwable){failure=t}
                try{overlay.close().get(10,TimeUnit.SECONDS)}catch(t:Throwable){if(failure==null)failure=t else failure!!.addSuppressed(t)}
                if(failure==null)owners.remove(this) else throw failure!!
            }
        }
        owners+=owned
        try {overlay.show().get(10,TimeUnit.SECONDS);watch.start();return owned}
        catch(t:Throwable){throw GesturePreparationFailure(owned,t)}
    }
    override fun openPlayback(user:Int,displayId:Int,touched:()->Unit,failed:(Throwable)->Unit):GesturePlaybackSession {
        check(!closed)
        val route=events.prepare(InputMethod.TOUCH,displayId,1) ?: throw CapabilityUnavailable("系统未提供可验证的手势注入接口")
        val signalLock=Any();var signal=CompletableDeferred<Unit>()
        lateinit var watch:PointerWatch
        watch=PointerWatch(displayId,{ synchronized(signalLock){signal.complete(Unit);signal=CompletableDeferred()} },
            {m->if(physical(m) && (m.actionMasked==0 || m.actionMasked==5))touched()},{synchronized(signalLock){signal.completeExceptionally(it)};failed(it)})
        val owned=object:GesturePlaybackSession {
            override fun geometry()=watch.current
            override suspend fun awaitGeometry(expected:GestureGeometry,timeoutMs:Long):GestureGeometry = withTimeout(timeoutMs) {
                // Every iteration is driven by an actual DisplayListener event, never timed polling.
                while(true) {
                    val changed=synchronized(signalLock){if(watch.current==expected)null else signal}
                    if(changed==null)break
                    changed.await()
                }
                watch.current
            }
            override fun inject(motion:GestureMotion):Boolean=inject(route,motion)
            override fun close(){watch.close();owners.remove(this)}
        }
        owners+=owned
        try{watch.start();return owned}catch(t:Throwable){throw GesturePreparationFailure(owned,t)}
    }
    private fun snapshot(e:MotionEvent):GestureMotion {
        require(e.pointerCount in 1..32 && e.historySize in 0..255)
        val props=(0 until e.pointerCount).map{GesturePointer(e.getPointerId(it),e.getToolType(it))}
        fun coords(p:Int,h:Int):GestureCoords {
            fun axis(a:Int)=if(h<0)e.getAxisValue(a,p)else e.getHistoricalAxisValue(a,p,h)
            return GestureCoords(axis(0),axis(1),axis(2),axis(3),axis(4),axis(5),axis(6),axis(7),axis(8),axis(25),axis(24))
        }
        val samples=(0 until e.historySize).map{h->GestureSample(e.getHistoricalEventTime(h),props.indices.map{coords(it,h)})}+
            GestureSample(e.eventTime,props.indices.map{coords(it,-1)})
        return GestureMotion(e.action,e.downTime,props,samples,if(e.isFromSource(InputDevice.SOURCE_STYLUS))0x4002 else 0x1002,e.metaState,e.buttonState,e.edgeFlags,e.flags)
    }
    private fun inject(route:SystemInputEvents.Route,m:GestureMotion):Boolean {
        val props=m.pointers.map{p->MotionEvent.PointerProperties().apply{id=p.id;toolType=p.tool}}.toTypedArray()
        fun coordinates(sample:GestureSample)=sample.coords.map{p->MotionEvent.PointerCoords().apply {
            x=p.x;y=p.y;pressure=p.pressure;size=p.size;touchMajor=p.touchMajor;touchMinor=p.touchMinor
            toolMajor=p.toolMajor;toolMinor=p.toolMinor;orientation=p.orientation;setAxisValue(25,p.tilt);setAxisValue(24,p.distance)
        }}.toTypedArray()
        val first=m.samples.first()
        val event=MotionEvent.obtain(m.downMs,first.timeMs,m.action,props.size,props,coordinates(first),m.metaState,m.buttonState,1f,1f,
            KeyCharacterMap.VIRTUAL_KEYBOARD,m.edgeFlags,m.source,m.flags)
        return try {m.samples.drop(1).forEach{event.addBatch(it.timeMs,coordinates(it),m.metaState)};route.send(event)}finally{event.recycle()}
    }
    override fun close() {
        closed=true;var error:Throwable?=null
        owners.toList().forEach{try{it.close()}catch(t:Throwable){if(error==null)error=t else error!!.addSuppressed(t)}}
        if(owners.isEmpty()){cached=null;events.close()}
        error?.let{throw it}
    }
}
