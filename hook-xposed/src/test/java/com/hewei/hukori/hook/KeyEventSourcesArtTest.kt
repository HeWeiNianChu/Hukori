package com.hewei.hukori.hook

import android.content.*
import android.hardware.input.InputManager
import android.os.*
import android.view.*
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.KeyGestureMachine
import io.github.libxposed.api.XposedInterface
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch

/** Actual Android events and production Hook adapter; all platform endpoints are owned fixtures.
 * No real service lookup, input injection, wake locks, Hook install or critical-process access. */
class KeyEventSourcesArtTest {
    @Before fun artOnly(){assumeTrue(System.getProperty("java.vm.name")=="Dalvik")}
    private class Context:ContextWrapper(null)
    private class Target {
        fun queue(event:KeyEvent,flags:Int)=1
        fun filter(event:InputEvent,flags:Int)=true
        fun focus(old:Any?,new:Any?)=true
        fun enable(enabled:Boolean){}
        fun owner(value:Any?){}
    }
    private class Environment:KeyInputEnvironment {
        override val touchSlop=8f
        override val interactive=true
        override val unlocked=true
        override val deviceIds=intArrayOf(1,2)
        override fun device(id:Int)=KeyInputEnvironment.Device(false,"owned-$id")
        var listener:InputManager.InputDeviceListener?=null
        var receiver:BroadcastReceiver?=null
        override fun registerDevices(listener:InputManager.InputDeviceListener,handler:Handler){this.listener=listener}
        override fun unregisterDevices(listener:InputManager.InputDeviceListener){check(this.listener===listener);this.listener=null}
        override fun registerReceiver(receiver:BroadcastReceiver,filter:IntentFilter,handler:Handler){this.receiver=receiver}
        override fun unregisterReceiver(receiver:BroadcastReceiver){check(this.receiver===receiver);this.receiver=null}
        override fun acquireWake(timeout:Long){error("interactive fixture must not acquire wake lock")}
        override fun releaseWake(){}
        override val wakeHeld=false
    }
    private class Port:KeyInputPort {
        override val service=Target()
        private fun method(name:String)=Target::class.java.declaredMethods.single{it.name==name}
        override val queueMethod=method("queue")
        override val filterMethod=method("filter")
        override val setFilterMethod=method("owner")
        override val focusMethod=method("focus")
        override val enableMethod=method("enable")
        val copies=KeyInputEventCopies()
        val calls=CopyOnWriteArrayList<String>()
        val injected=CopyOnWriteArrayList<InputEvent>()
        var failDisable=false
        var enabled=false
        var external=false
        var beforeInject:((InputEvent)->Unit)?=null
        override fun isNativeReceiver(receiver:Any?,args:List<Any?>)=receiver===service
        override fun enabledArg()=0
        override fun enable(value:Boolean){if(!value && failDisable)error("owned release failure");enabled=value}
        override fun <T> withFilterLock(block:()->T)=block()
        override fun externalFilterEnabled()=external
        private fun label(event:InputEvent)=when(event){
            is KeyEvent->"key:${event.keyCode}:${event.action}:${event.isCanceled}"
            is MotionEvent->"mouse:${event.actionMasked}:${event.buttonState}:${event.actionButton}"
            else->error("event")
        }
        override fun originalPolicy(event:KeyEvent,flags:Int):Int{calls.add("policy:${label(event)}");return 1}
        override fun originalFilter(event:InputEvent,flags:Int):Boolean{calls.add("filter:${label(event)}");recycleInput(event);return !external}
        override fun injectFiltered(event:InputEvent,flags:Int):Boolean{beforeInject?.invoke(event);calls.add("inject:${label(event)}");injected.add(copyInput(event));return true}
        override fun display(event:InputEvent)=copies.display(event)
        override fun retime(event:KeyEvent,offset:Long)=copies.retime(event,offset)
        override fun retime(event:MotionEvent,offset:Long)=copies.retime(event,offset)
        override fun cancelled(event:KeyEvent)=copies.cancelled(event)
    }
    @Suppress("UNCHECKED_CAST") private fun <T> proxy(type:Class<T>,call:(String,Array<out Any?>)->Any?):T =
        Proxy.newProxyInstance(type.classLoader,arrayOf(type)){_,method,args->call(method.name,args ?: emptyArray())} as T
    private class Fixture(rows:List<KeyGestureMachine.Subscription>,private val test:KeyEventSourcesArtTest,private val collectHits:Boolean=true):AutoCloseable {
        val port=Port();val env=Environment()
        val callbacks=LinkedHashMap<Method,XposedInterface.Hooker>()
        val hits=ArrayList<KeyGestureMachine.Match>();val intercepted=ArrayList<Boolean>()
        val errors=CopyOnWriteArrayList<String>()
        val api=test.proxy(XposedInterface::class.java){name,_->error("Unexpected real API call: $name")}
        val source=KeyEventSources(Context(),javaClass.classLoader!!,api,{method,_,hook->
            callbacks[method]=hook
            test.proxy(XposedInterface.HookHandle::class.java){name,_->when(name){"unhook"->{callbacks.remove(method);null};else->error(name)}}
        },0,1,{_,_->true},{true},rows,{match,held,_,_->if(collectHits){hits.add(match);intercepted.add(held)};true},{if(it!=null)errors.add(it)},env,{port}).start()
        fun call(method:Method,vararg arguments:Any?):Any? {
            val chain=test.proxy(XposedInterface.Chain::class.java){name,args->when(name){
                "getExecutable"->method;"getThisObject"->port.service;"getArgs"->arguments.toList();"getArg"->arguments[args[0] as Int]
                "proceed"->when(method){
                    port.queueMethod->port.originalPolicy(arguments[0] as KeyEvent,arguments[1] as Int)
                    port.filterMethod->port.originalFilter(arguments[0] as InputEvent,arguments[1] as Int)
                    port.focusMethod->true
                    else->null
                }
                else->error(name)
            }}
            return callbacks.getValue(method).intercept(chain)
        }
        fun key(code:Int,down:Boolean,at:Long,start:Long=at,device:Int=1,source:Int=InputDevice.SOURCE_KEYBOARD,flags:Int=0,repeat:Int=0){
            val event=KeyEvent(start,at,if(down)0 else 1,code,repeat,0,device,0,0,source)
            call(port.queueMethod,event,flags)
            if(port.enabled && flags and KeyInputContracts.POLICY_INJECTED==0)call(port.filterMethod,KeyEvent(event),flags)
        }
        fun motion(action:Int,buttons:Int,at:Long,start:Long,button:Int=0,x:Float=0f,device:Int=1){
            val event=test.motion(action,buttons,at,start,button,x,device)
            call(port.filterMethod,event,KeyInputContracts.POLICY_PASS_TO_USER)
        }
        fun settle(){
            val field=KeyEventSources::class.java.getDeclaredField("replay").apply{isAccessible=true}
            (field.get(source) as? KeyReplayQueue)?.awaitIdle()
        }
        override fun close(){source.close();check(callbacks.isEmpty());check(env.listener==null && env.receiver==null);port.injected.forEach(::recycleInput)}
    }
    private fun row(code:Int=25,mouse:Boolean=false,intercept:Boolean=true,gesture:KeyGesture=KeyGesture.SINGLE)=
        KeyGestureMachine.Subscription("owned","trigger-$code-$mouse",KeyTriggers.SINGLE,KeyTriggerConfiguration(
            gesture=gesture,intercept=intercept,steps=listOf(KeyChord(members=listOf(KeyMember(button=KeyButton(if(mouse)KeyInputKind.MOUSE else KeyInputKind.KEY,code)))))))
    private fun motion(action:Int,buttons:Int,at:Long,start:Long,button:Int=0,x:Float=0f,device:Int=1):MotionEvent {
        val props=arrayOf(MotionEvent.PointerProperties().apply{id=0;toolType=MotionEvent.TOOL_TYPE_MOUSE})
        val coords=arrayOf(MotionEvent.PointerCoords().apply{this.x=x;y=30f;pressure=if(buttons==0)0f else 1f})
        return MotionEvent.obtain(start,at,action,1,props,coords,0,buttons,1f,1f,device,0,InputDevice.SOURCE_MOUSE,0).also{
            MotionEvent::class.java.getDeclaredMethod("setActionButton",Integer.TYPE).invoke(it,button)
        }
    }
    @Test fun matchedPhysicalClickNeverReachesPolicyFilterOrNative(){
        Fixture(listOf(row()),this).use{f->val at=SystemClock.uptimeMillis();f.key(25,true,at);f.key(25,false,at,at);f.settle()
            assertEquals(1,f.hits.size);assertEquals(listOf(true),f.intercepted);assertTrue(f.port.calls.isEmpty());assertTrue(f.errors.isEmpty())}
    }
    @Test fun injectedKeysHaveNoPairedFilterAndCannotLeaveAShutdownLease(){
        Fixture(listOf(row()),this).use{f->val at=SystemClock.uptimeMillis();f.key(25,true,at,flags=KeyInputContracts.POLICY_INJECTED);f.key(25,false,at,at,flags=KeyInputContracts.POLICY_INJECTED)
            assertEquals(1,f.hits.size);assertEquals(listOf(false),f.intercepted);assertEquals(2,f.port.calls.size);assertTrue(f.source.idle())}
    }
    @Test fun mouseButtonReleaseAndTrailingUpNeverResurrectSuppressedButton(){
        Fixture(listOf(row(1,true)),this).use{f->val at=SystemClock.uptimeMillis()
            f.motion(MotionEvent.ACTION_DOWN,1,at,at);f.motion(MotionEvent.ACTION_BUTTON_PRESS,1,at,at,1)
            f.motion(MotionEvent.ACTION_BUTTON_RELEASE,0,at,at,1);f.motion(MotionEvent.ACTION_UP,0,at,at)
            f.settle();assertEquals(1,f.hits.size);assertEquals(listOf(true),f.intercepted)
            assertTrue(f.port.injected.isEmpty());assertTrue(f.errors.isEmpty())}
    }
    @Test fun syntheticMouseSideKeysShareOneGestureAndPreserveKeyAliasSubscribers(){
        Fixture(listOf(row(8,true),row(4,intercept=false)),this).use{f->val at=SystemClock.uptimeMillis()
            f.key(4,true,at,source=InputDevice.SOURCE_MOUSE)
            f.motion(MotionEvent.ACTION_HOVER_MOVE,8,at,at);f.motion(MotionEvent.ACTION_BUTTON_PRESS,8,at,at,8)
            f.motion(MotionEvent.ACTION_BUTTON_RELEASE,0,at,at,8);f.motion(MotionEvent.ACTION_HOVER_MOVE,0,at,at)
            f.key(4,false,at,at,source=InputDevice.SOURCE_MOUSE);f.settle()
            assertEquals(setOf("trigger-8-true","trigger-4-false"),f.hits.map{it.subscription.triggerId}.toSet())
            assertTrue(f.port.calls.none{it.contains("key:4")});assertTrue(f.errors.isEmpty())}
    }
    @Test fun sourceUpdateKeepsTheReleaseOfAnAlreadySuppressedDownSuppressed(){
        Fixture(listOf(row(gesture=KeyGesture.DOUBLE)),this).use{f->val at=SystemClock.uptimeMillis();f.key(25,true,at)
            f.source.update(listOf(row()),2);f.key(25,false,at,at);f.settle()
            assertTrue(f.hits.isEmpty());assertTrue(f.port.calls.none{it.startsWith("policy:key:25:1")});assertTrue(f.errors.isEmpty())}
    }
    @Test fun retimedMotionPreservesPointerHistoryCoordinatesAndEventMetadata(){
        val at=SystemClock.uptimeMillis();val original=motion(MotionEvent.ACTION_MOVE,1,at,at-20,x=10f)
        original.addBatch(at+10,20f,35f,1f,1f,0);original.offsetLocation(3f,4f)
        val copy=KeyInputEventCopies().retime(original,100)
        try{assertEquals(original.eventTime+100,copy.eventTime);assertEquals(original.downTime+100,copy.downTime)
            assertEquals(original.historySize,copy.historySize);assertEquals(original.getHistoricalEventTime(0)+100,copy.getHistoricalEventTime(0))
            assertEquals(original.x,copy.x,0f);assertEquals(original.rawX,copy.rawX,0f);assertEquals(original.source,copy.source);assertEquals(original.buttonState,copy.buttonState)
        }finally{copy.recycle();original.recycle()}
    }
    @Test fun dragRestoresEveryFrameAndItsFinalRelease(){
        Fixture(listOf(row(1,true)),this).use{f->val at=SystemClock.uptimeMillis()
            f.motion(MotionEvent.ACTION_DOWN,1,at,at);f.motion(MotionEvent.ACTION_BUTTON_PRESS,1,at,at,1)
            f.motion(MotionEvent.ACTION_MOVE,1,at,at,x=20f)
            f.motion(MotionEvent.ACTION_BUTTON_RELEASE,0,at,at,1,x=20f);f.motion(MotionEvent.ACTION_UP,0,at,at,x=20f)
            f.settle();assertTrue(f.hits.isEmpty());assertTrue(f.errors.isEmpty())
            assertEquals(listOf(0,11,2,12,1),f.port.injected.map{(it as MotionEvent).actionMasked})
            assertTrue(f.source.idle())}
    }
    @Test fun partialButtonSnapshotsCannotReleaseAnotherHeldMember(){
        val combo=row(1,true).let{it.copy(provider=KeyTriggers.CHORD,config=it.config.copy(steps=listOf(KeyChord(members=listOf(
            KeyMember(button=KeyButton(KeyInputKind.MOUSE,1)),KeyMember(button=KeyButton(KeyInputKind.MOUSE,2)))))))}
        Fixture(listOf(combo),this).use{f->val at=SystemClock.uptimeMillis()
            f.motion(MotionEvent.ACTION_DOWN,3,at,at)
            f.motion(MotionEvent.ACTION_BUTTON_PRESS,1,at,at,1);f.motion(MotionEvent.ACTION_BUTTON_PRESS,3,at,at,2)
            f.motion(MotionEvent.ACTION_BUTTON_RELEASE,2,at,at,1);assertTrue(f.hits.isEmpty())
            f.motion(MotionEvent.ACTION_BUTTON_RELEASE,0,at,at,2);f.motion(MotionEvent.ACTION_UP,0,at,at)
            f.settle();assertEquals(1,f.hits.size);assertEquals(2,f.hits.single().strokes.size)
            assertTrue(f.port.injected.isEmpty());assertTrue(f.errors.isEmpty());assertTrue(f.source.idle())}
    }
    @Test fun aSuppressedButtonDoesNotSuppressTheOtherButtonsDrag(){
        Fixture(listOf(row(1,true)),this).use{f->val at=SystemClock.uptimeMillis()
            f.motion(MotionEvent.ACTION_DOWN,3,at,at);f.motion(MotionEvent.ACTION_BUTTON_PRESS,1,at,at,1);f.motion(MotionEvent.ACTION_BUTTON_PRESS,3,at,at,2)
            f.motion(MotionEvent.ACTION_BUTTON_RELEASE,2,at,at,1);f.motion(MotionEvent.ACTION_MOVE,2,at,at)
            f.motion(MotionEvent.ACTION_MOVE,2,at,at,x=20f)
            f.motion(MotionEvent.ACTION_BUTTON_RELEASE,0,at,at,2,x=20f);f.motion(MotionEvent.ACTION_UP,0,at,at,x=20f)
            f.settle();assertEquals(1,f.hits.size);assertEquals(listOf(true),f.intercepted)
            val events=f.port.injected.map{it as MotionEvent}
            assertEquals(listOf(0,11,2,2,12,1),events.map{it.actionMasked})
            assertTrue(events.all{it.buttonState and 1==0 && it.actionButton!=1});assertTrue(f.errors.isEmpty())}
    }
    @Test fun focusCancelConsumesTheTrailingUpAndCannotTriggerAClick(){
        Fixture(listOf(row()),this).use{f->val at=SystemClock.uptimeMillis();f.key(25,true,at)
            f.call(f.port.focusMethod,Any(),Any());f.key(25,false,at,at);f.settle()
            assertTrue(f.hits.isEmpty());assertTrue(f.port.calls.isEmpty());assertTrue(f.errors.isEmpty())}
    }
    @Test fun focusReplayRestoresBothHalvesWithoutRecognizingAClick(){
        val replay=row().let{it.copy(config=it.config.copy(windowChange=KeyWindowChange.REPLAY))}
        Fixture(listOf(replay),this).use{f->val at=SystemClock.uptimeMillis();f.key(25,true,at)
            f.call(f.port.focusMethod,Any(),Any());f.key(25,false,at,at);f.settle()
            assertTrue(f.hits.isEmpty());assertEquals(listOf(0,1),f.port.injected.map{(it as KeyEvent).action})
            assertTrue(f.errors.isEmpty());assertTrue(f.source.idle())}
    }
    @Test fun captureCapacityRestoresRepeatsAndReleaseInOrder(){
        Fixture(listOf(row(gesture=KeyGesture.DOUBLE)),this).use{f->val at=SystemClock.uptimeMillis();f.key(25,true,at)
            repeat(300){f.key(25,true,at,at,repeat=it+1)}
            f.key(25,false,at,at);f.settle()
            val events=f.port.injected.map{it as KeyEvent}
            assertEquals(302,events.size);assertEquals((0..300).toList(),events.dropLast(1).map{it.repeatCount})
            assertEquals(KeyEvent.ACTION_UP,events.last().action);assertTrue(f.errors.isEmpty())}
    }
    @Test fun externalFilterReplacementDoesNotReplayIntoTheNewOwner(){
        Fixture(listOf(row()),this).use{f->val at=SystemClock.uptimeMillis();f.key(25,true,at)
            f.port.external=true;f.call(f.port.setFilterMethod,Any());f.key(25,false,at,at);f.settle()
            assertTrue(f.hits.isEmpty());assertTrue(f.port.calls.isEmpty());assertTrue(f.errors.isEmpty())}
    }
    @Test fun shutdownWaitsForThePhysicalFrameAlreadyHeldByPrequeue(){
        Fixture(listOf(row()),this).use{f->val at=SystemClock.uptimeMillis();val event=KeyEvent(at,at,0,25,0,0,1,0)
            assertEquals(0,f.call(f.port.queueMethod,event,0))
            val pending=assertThrows(KeyInputDrainPending::class.java){f.source.close()}
            assertFalse(pending.ready.isDone)
            f.call(f.port.filterMethod,KeyEvent(event),0)
            assertFalse(pending.ready.isDone)
            f.key(25,false,at,at)
            pending.ready.get(2,TimeUnit.SECONDS);f.source.close()
            assertTrue(f.callbacks.isEmpty());assertFalse(f.port.enabled);assertTrue(f.port.calls.isEmpty())}
    }
    @Test fun shutdownOfAMatchedHeldKeyConsumesItsRepeatsAndReleaseWithoutANewGesture(){
        Fixture(listOf(row(gesture=KeyGesture.DOWN)),this).use{f->val at=SystemClock.uptimeMillis();f.key(25,true,at)
            assertEquals(1,f.hits.size)
            val pending=assertThrows(KeyInputDrainPending::class.java){f.source.close()}
            f.key(25,true,at,at,repeat=1);assertFalse(pending.ready.isDone)
            f.key(25,false,at,at);pending.ready.get(2,TimeUnit.SECONDS)
            assertEquals(1,f.hits.size);assertTrue(f.port.calls.isEmpty());f.source.close()}
    }
    @Test fun shutdownOfAnInterceptedMouseWaitsForTheFinalPointerSnapshot(){
        Fixture(listOf(row(1,true,gesture=KeyGesture.DOWN)),this).use{f->val at=SystemClock.uptimeMillis()
            f.motion(MotionEvent.ACTION_DOWN,1,at,at);f.motion(MotionEvent.ACTION_BUTTON_PRESS,1,at,at,1)
            val pending=assertThrows(KeyInputDrainPending::class.java){f.source.close()}
            f.motion(MotionEvent.ACTION_BUTTON_RELEASE,0,at,at,1);assertFalse(pending.ready.isDone)
            f.motion(MotionEvent.ACTION_UP,0,at,at);pending.ready.get(2,TimeUnit.SECONDS)
            f.source.close();assertTrue(f.port.injected.isEmpty());assertTrue(f.callbacks.isEmpty())}
    }
    @Test fun replayOfOneDeviceDoesNotTakeOverAnotherDevicesAlreadyDeliveredDown(){
        Fixture(listOf(row(gesture=KeyGesture.DOUBLE)),this).use{f->val at=SystemClock.uptimeMillis()
            f.key(26,true,at,device=2)
            val entered=CountDownLatch(1);val proceed=CountDownLatch(1)
            f.port.beforeInject={entered.countDown();check(proceed.await(2,TimeUnit.SECONDS))}
            try {
                f.key(25,true,at);repeat(256){f.key(25,true,at,at,repeat=it+1)}
                assertTrue(entered.await(2,TimeUnit.SECONDS));f.key(26,false,at,at,device=2)
                assertEquals(2,f.port.calls.count{it.startsWith("policy:key:26:")})
                f.key(25,false,at,at)
            }finally{proceed.countDown()}
            f.settle();assertTrue(f.port.injected.none{it is KeyEvent && it.keyCode==26});assertTrue(f.errors.isEmpty())}
    }
    @Test fun blockedReplayHasABoundedFailureAndBalancesOnlyOnceAfterTheWriteReturns(){
        Fixture(listOf(row(gesture=KeyGesture.DOUBLE)),this).use{f->val at=SystemClock.uptimeMillis()
            val entered=CountDownLatch(1);val proceed=CountDownLatch(1)
            f.port.beforeInject={entered.countDown();check(proceed.await(5,TimeUnit.SECONDS))}
            try {
                f.key(25,true,at);repeat(256){f.key(25,true,at,at,repeat=it+1)}
                assertTrue(entered.await(2,TimeUnit.SECONDS))
                repeat(1600){f.key(25,true,at,at,repeat=257+it)}
                f.key(25,false,at,at)
                assertTrue(f.source.counters().getValue("按键输入缓冲溢出")>0)
                assertTrue(f.source.counters().getValue("按键派发丢弃")>0)
            }finally{proceed.countDown()}
            f.settle()
            val events=f.port.injected.filterIsInstance<KeyEvent>()
            assertEquals(1,events.count{it.action==KeyEvent.ACTION_DOWN})
            assertEquals(1,events.count{it.action==KeyEvent.ACTION_UP && it.isCanceled})
            assertTrue(f.hits.isEmpty());assertTrue(f.source.idle())}
    }
    @Test fun failedFilterLeaseReleaseKeepsOwnershipUntilSuccessfulExplicitRetry(){
        val f=Fixture(listOf(row()),this)
        f.port.failDisable=true
        try {f.source.close();fail("release failure expected")}catch(_:IllegalStateException){}
        assertTrue(f.port.enabled);assertTrue(f.callbacks.isNotEmpty())
        f.port.failDisable=false;f.close();assertFalse(f.port.enabled)
    }
    @Test fun ownedArtSourceCallbackAndIdleBenchmark(){
        fun measure(label:String,body:()->Unit){
            repeat(2000){body()}
            val samples=LongArray(6000)
            val beforeBytes=Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
            val cpu=Debug.threadCpuTimeNanos()
            repeat(samples.size){i->val start=System.nanoTime();body();samples[i]=System.nanoTime()-start}
            val cpuNs=Debug.threadCpuTimeNanos()-cpu
            val afterBytes=Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull()
            samples.sort()
            println("HUKORI_KEYS_BENCH="+org.json.JSONObject().put("case",label).put("events",samples.size)
                .put("p95Ns",samples[(samples.size*0.95).toInt()]).put("p99Ns",samples[(samples.size*0.99).toInt()])
                .put("cpuNsPerEvent",cpuNs/samples.size).put("bytesPerEvent",if(beforeBytes!=null && afterBytes!=null)(afterBytes-beforeBytes)/samples.size else -1)
                .put("scope","Owned ART adapter, reused fixture Chain; no actual framework Hook or action execution"))
        }
        for(count in listOf(1,10,100))for(overlap in listOf(false,true)){
            val rows=(0 until count).map{i->row(if(overlap)25 else 25+i,intercept=false).let {r->
                r.copy(triggerId="bench-$i",config=if(overlap)r.config.copy(gesture=KeyGesture.LONG,longMs=500+i.toLong())else r.config)
            }}
            Fixture(rows,this,false).use{f->
                val at=SystemClock.uptimeMillis()
                // Prebuilt virtual 1000Hz events exclude construction from callback timing.
                val events=Array(8000){i->KeyEvent(at+(i/2)*2,at+i,if(i%2==0)KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,25,0,0,1,0,0,InputDevice.SOURCE_KEYBOARD)}
                var index=0
                var current:InputEvent=events[0]
                val chain=proxy(XposedInterface.Chain::class.java){name,args->when(name){
                    "getThisObject"->f.port.service;"getArg"->if(args[0]==0)current else 0;"proceed"->1;else->error(name)
                }}
                val hook=f.callbacks.getValue(f.port.queueMethod)
                measure("keys-$count-${if(overlap)"overlapping" else "indexed"}"){current=events[index++];hook.intercept(chain)}
                assertTrue(f.source.idle());assertTrue(f.errors.isEmpty())
            }
        }
        Fixture(listOf(row(1,true,false)),this,false).use{f->
            val at=SystemClock.uptimeMillis()
            f.motion(MotionEvent.ACTION_DOWN,1,at,at)
            val event=motion(MotionEvent.ACTION_MOVE,1,at,at)
            val chain=proxy(XposedInterface.Chain::class.java){name,args->when(name){
                "getThisObject"->f.port.service;"getArg"->if(args[0]==0)event else 0;"proceed"->true;else->error(name)
            }}
            val hook=f.callbacks.getValue(f.port.filterMethod)
            measure("mouse-held-unchanged-high-rate"){hook.intercept(chain)}
            event.recycle();f.motion(MotionEvent.ACTION_BUTTON_RELEASE,0,at,at,1);f.motion(MotionEvent.ACTION_UP,0,at,at)
            assertTrue(f.source.idle());assertTrue(f.errors.isEmpty())
        }
    }

}
