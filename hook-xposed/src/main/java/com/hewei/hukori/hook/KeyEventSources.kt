package com.hewei.hukori.hook

import android.content.*
import android.hardware.input.InputManager
import android.os.*
import android.view.*
import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.*

internal class KeyInputDrainPending(val ready:CompletableFuture<Unit>) : IllegalStateException("等待已按下的按键释放")

/** One event-driven owner per published key plan. Input callbacks never call the rule engine. */
internal class KeyEventSources(private val context: Context, private val loader: ClassLoader,
    private val api: XposedInterface, private val install: (Method,String,XposedInterface.Hooker)->XposedInterface.HookHandle,
    private val sourceUser: Int, @Volatile private var revision: Long, private val isCurrent: (Int,Long) -> Boolean,
    private val isCurrentUser: (Int)->Boolean,
    private var subscriptions: List<KeyGestureMachine.Subscription>, private val emit: (KeyGestureMachine.Match,Boolean,Int,Long)->Boolean,
    private val problem: (String?)->Unit,
    private val environment: KeyInputEnvironment = AndroidKeyInputEnvironment(context),
    private val platformFactory: (Boolean)->KeyInputPort = {KeyInputPlatform(api,loader,it)}) : AutoCloseable {
    private val gate=GenerationGate()
    private val drained=CompletableFuture<Unit>()
    private val handles=SourceResources()
    private val lock=Any()
    private val serial=AtomicLong()
    private val callbackFailures=AtomicLong()
    private val eventDrops=AtomicLong()
    private lateinit var timingThread:HandlerThread
    private lateinit var handler:Handler
    private var replayThread:HandlerThread?=null
    private var replayHandler:Handler?=null
    private val replaying=ThreadLocal.withInitial {false}
    private val filterNeeded=subscriptions.any { row -> row.config.intercept || row.tokens.any { it and 0x10000!=0 } }
    private val mouseNeeded=subscriptions.any { row -> row.tokens.any { it and 0x10000!=0 } }
    private var interceptors=subscriptions.filter {it.config.intercept}.flatMap {row -> row.tokens.map {it to row} }.groupBy({it.first},{it.second})
    private lateinit var platform: KeyInputPort
    private lateinit var replay: KeyReplayQueue
    private lateinit var capture: KeyInputCapture<InputEvent>
    private val mouse=KeyMouseButtons(environment.touchSlop)
    @Volatile private var devices=emptyMap<Int,KeyInputEnvironment.Device>()
    private val inputDisplay=runCatching {InputEvent::class.java.getMethod("getDisplayId")}.getOrNull()
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    @android.annotation.SuppressLint("SoonBlockedPrivateApi")
    private val recycle=InputEvent::class.java.getDeclaredMethod("recycle").apply {isAccessible=true}
    @Volatile private var interactive=environment.interactive
    @Volatile private var unlocked=false
    @Volatile private var closed=false
    @Volatile private var filterLease=false
    private var registeredReceiver=false
    private var registeredDevices=false
    private var scheduledAt: Long?=null
    private var wakeUntil=0L
    private var desiredWake=0L
    @Volatile private var readiness=false
    @Volatile private var externalFilterEpoch=0L
    @Volatile private var inputUserValid=true
    private var overloaded=false
    private val nextStroke:()->Long={serial.incrementAndGet()}
    private fun stillCurrent()=!closed && !overloaded && readiness && inputUserValid && isCurrent(sourceUser,revision)
    fun canUpdate(rows:List<KeyGestureMachine.Subscription>) = !closed && inputUserValid && isCurrentUser(sourceUser) &&
        filterNeeded==rows.any {it.config.intercept || it.tokens.any {token->token and 0x10000!=0}} &&
        mouseNeeded==rows.any {it.tokens.any {token->token and 0x10000!=0}} &&
        subscriptions.any {it.config.screen==KeyScreen.UNLOCKED}==rows.any {it.config.screen==KeyScreen.UNLOCKED}
    fun update(rows:List<KeyGestureMachine.Subscription>,nextRevision:Long) = synchronized(lock) {
        check(canUpdate(rows))
        if (subscriptions == rows) { revision=nextRevision; return@synchronized }
        machine.clear();capture.cancelAll();pressed.values.forEach{it.canceled=true}
        if(::replay.isInitialized)replay.cancel()
        subscriptions=rows
        interceptors=rows.filter{it.config.intercept}.flatMap {row->row.tokens.map{it to row}}.groupBy({it.first},{it.second})
        machine.configure(rows);revision=nextRevision;schedule()
    }
    private data class Physical(val device: Int,val display: Int,val token: Int)
    private data class Stroke(val id: Long,val downTime: Long,var keyDown: Boolean=false,var mouseDown: Boolean=false,var canceled:Boolean=false,var quarantinedPairs:Int=0)
    private data class EventKey(val device: Int,val code: Int,val time: Long,val downTime: Long,val action: Int,val repeat: Int)
    private data class Deferred(val input:KeyGestureMachine.Input,val flags: Int,val end: Boolean,val side:Boolean)
    private val pressed=HashMap<Physical,Stroke>()
    private val deferred=LinkedHashMap<EventKey,Deferred>()
    private data class PointerCapture(val sentinel:Long,val buttons:MutableMap<Int,Long> = LinkedHashMap())
    private val capturedMouse=HashMap<Long,PointerCapture>()
    private fun pointerKey(device:Int,display:Int)=(device.toLong() shl 32) xor (display.toLong() and 0xffffffffL)
    private fun rememberButton(session:PointerCapture,button:Int,stroke:Long) {
        if(session.buttons[button]==stroke)return
        session.buttons.put(button,stroke)?.let(capture::unpin)
        capture.pin(stroke)
    }
    private fun endPointer(key:Long) {capturedMouse.remove(key)?.let {session->
        session.buttons.values.forEach(capture::unpin);capture.end(session.sentinel)
    }}
    private val machine=KeyGestureMachine { match ->
        val intercepted=match.subscription.config.intercept && capture.canConsume(match.strokes)
        val accepted=stillCurrent() && emit(match,intercepted,sourceUser,revision)
        if(accepted && intercepted)capture.consume(match.strokes)
        if(!accepted)eventDrops.incrementAndGet()
        accepted
    }
    private val timer=Runnable { guarded {
        synchronized(lock) {
            val now=SystemClock.uptimeMillis();scheduledAt=null
            // Native already delivered the physical event to prequeue. Its paired filter frame
            // must enter the recognizer before a simultaneous deadline can expire the gesture.
            if(deferred.isNotEmpty())return@synchronized
            if(stillCurrent()) {machine.deadline(now);capture.reconcile(machine.claims(),now);capture.expire(now)}
            else {machine.clear();capture.cancelAll()}
            schedule()
        }
    } }
    private val deviceListener=object:InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(id:Int)=refreshDevice(id)
        override fun onInputDeviceChanged(id:Int) {removeDevice(id);refreshDevice(id)}
        override fun onInputDeviceRemoved(id:Int)=removeDevice(id)
    }
    private val receiver=object:BroadcastReceiver() {
        override fun onReceive(ctx:Context,intent:Intent) {guarded {synchronized(lock) {
            keyguardRevision++
            when(intent.action) {
                Intent.ACTION_SCREEN_ON -> interactive=true
                Intent.ACTION_SCREEN_OFF -> {interactive=false;unlocked=false}
                Intent.ACTION_USER_PRESENT -> unlocked=true
            }
            machine.restrictScreen(interactive,unlocked);capture.reconcile(machine.claims(),SystemClock.uptimeMillis())
            schedule()
        } } }
    }
    private inline fun guarded(block:()->Unit) {
        if(!gate.enter())return
        try {block()}catch(t:Throwable) {callbackFailures.incrementAndGet();reportFailure(t)}
        finally {gate.leave();if(!gate.accepting && gate.active==0L)drained.complete(Unit)}
    }
    private fun leaveGate(){gate.leave();if(!gate.accepting && gate.active==0L)drained.complete(Unit)}
    private inline fun filterGuarded(block:()->Unit){
        // The encompassing Hook wrapper or the paired prequeue hold owns this callback.
        try{block()}catch(t:Throwable){callbackFailures.incrementAndGet();reportFailure(t)}
    }
    private var keyguardRevision=0L
    private fun focusChanged(){
        machine.clear();pressed.values.forEach{it.canceled=true}
        val cancel=capture.focusChanged()
        if(cancel && ::replay.isInitialized)replay.cancel()
        schedule()
    }
    private fun overload(){
        machine.clear();capture.abortAll();pressed.values.forEach{it.canceled=true}
        if(::replay.isInitialized)replay.cancel()
        overloaded=true
        eventDrops.incrementAndGet();reportFailure(IllegalStateException("key_input_capacity"))
    }
    private fun reportFailure(t:Throwable) {
        // A single coalesced control notification; logging/I/O stays off the input callback.
        if(::handler.isInitialized && reportPending.compareAndSet(false,true)) handler.post {reportPending.set(false);problem("按键来源异常：${t.javaClass.simpleName}")}
    }
    private val reportPending=java.util.concurrent.atomic.AtomicBoolean()
    fun start(): KeyEventSources {
        try {
            platform=platformFactory(filterNeeded)
            timingThread=HandlerThread("hukori-key-deadlines").apply{start()}
            handler=Handler(timingThread.looper)
            if(filterNeeded){
                replayThread=HandlerThread("hukori-key-replay").apply{start()}
                replayHandler=Handler(requireNotNull(replayThread).looper)
                replay=KeyReplayQueue(requireNotNull(replayHandler),platform,
                    {work->replaying.set(true);try{work()}finally{replaying.remove()}},{inputUserValid && isCurrentUser(sourceUser)}, {externalFilterEpoch},
                    {guarded{synchronized(lock){capture.replayAvailable();if(overloaded && pressed.isEmpty() && capturedMouse.isEmpty() && replay.idle())overloaded=false;schedule()}}},::reportFailure)
            }
            capture=KeyInputCapture(::copyInput,::recycleInput,{frames->if(::replay.isInitialized)replay.offer(frames)else false})
            machine.configure(subscriptions)
            environment.registerDevices(deviceListener,handler);registeredDevices=true
            // Snapshot and listener updates publish on the same worker. A late initial read
            // therefore cannot overwrite a device removal/change already delivered there.
            val devicesReady=CompletableFuture<Unit>()
            check(handler.post {try{environment.deviceIds.forEach(::refreshDevice);devicesReady.complete(Unit)}catch(t:Throwable){devicesReady.completeExceptionally(t)}})
            devicesReady.get(2,TimeUnit.SECONDS)
            val filter=IntentFilter().apply {addAction(Intent.ACTION_SCREEN_ON);addAction(Intent.ACTION_SCREEN_OFF);addAction(Intent.ACTION_USER_PRESENT)}
            environment.registerReceiver(receiver,filter,handler);registeredReceiver=true
            prepareKeyguard()
            add(platform.queueMethod,"prequeue",::beforeQueue)
            if(filterNeeded) {
                add(requireNotNull(platform.filterMethod),"filter",::filter)
                add(requireNotNull(platform.enableMethod),"filter-lease") {chain ->
                    if(filterLease && platform.isNativeReceiver(chain.thisObject,chain.args)) {
                        val args=chain.args.toTypedArray();args[platform.enabledArg()]=true;chain.proceed(args)
                    } else chain.proceed()
                }
                add(requireNotNull(platform.setFilterMethod),"filter-owner") {chain ->
                    if(chain.thisObject===platform.service)guarded {synchronized(lock) {externalFilterEpoch++;machine.clear();pressed.values.forEach{it.canceled=true};capture.cancelAll();replay.cancel();schedule()}}
                    chain.proceed()
                }
            }
            add(platform.focusMethod,"focus") {chain ->
                // Invalidate before the new focus becomes observable; an exception is also a gap.
                if(platform.focusMethod.declaringClass.name==KeyInputContracts.IMS) {
                    if(chain.getArg(0)!=chain.getArg(1))guarded {synchronized(lock) {focusChanged()}}
                    chain.proceed()
                } else {
                    val result=chain.proceed()
                    if(result==true)guarded {synchronized(lock) {focusChanged()}}
                    result
                }
            }
            if(filterNeeded)platform.withFilterLock {filterLease=true;platform.enable(true)}
            readiness=true
            problem(null)
            return this
        } catch(t:Throwable) {try{close()}catch(cleanup:Throwable){t.addSuppressed(cleanup)};throw t}
    }
    private fun prepareKeyguard() {
        if(subscriptions.none {it.config.screen==KeyScreen.UNLOCKED})return
        val method=SystemSourceMethods(loader).serviceVariant("keys.keyguard/1",KeyInputContracts.keyguard)
        add(method,"keyguard") {chain ->
            val result=chain.proceed()
            if(chain.args.size==1 || chain.getArg(1)==sourceUser)guarded {synchronized(lock) {
                keyguardRevision++;unlocked=chain.getArg(0)==false
                if(!unlocked) {machine.restrictScreen(interactive,false);capture.reconcile(machine.claims(),SystemClock.uptimeMillis());schedule()}
            }}
            result
        }
        // One initial state read, after subscribing. Holding only this source lock cannot block input
        // because installation has not admitted input callbacks yet.
        val ticket=synchronized(lock){keyguardRevision}
        val initial=environment.unlocked
        synchronized(lock){if(ticket==keyguardRevision)unlocked=initial}
    }
    private fun add(method:Method,name:String,callback:(XposedInterface.Chain)->Any?) {
        val handle=install(method,"hukori.keys.$name",XposedInterface.Hooker {chain->
            if(!gate.enter()) {
                // A prequeue callback owns an extra in-flight hold until native invokes filter.
                // Retirement must let that already-deferred frame finish, even after pause.
                val event=if(name=="filter")chain.getArg(0) as? KeyEvent else null
                if(event!=null && synchronized(lock){eventKey(event) in deferred ||
                    pressed[Physical(event.deviceId,display(event),token(event))]?.quarantinedPairs?.let{it>0}==true})callback(chain) else chain.proceed()
            } else try{callback(chain)}finally{leaveGate()}
        })
        handles.handles.add(AutoCloseable {handle.unhook()})
    }
    private fun refreshDevice(id:Int) {
        if(closed)return
        val device=environment.device(id) ?: return
        devices=devices+(id to device)
    }
    private fun removeDevice(id:Int) {guarded {synchronized(lock) {
        val ids=pressed.filterKeys {it.device==id}.values.mapTo(HashSet()){it.id}
        pressed.filterKeys {it.device==id}.values.forEach{it.keyDown=false;it.mouseDown=false;it.canceled=true}
        ids.addAll(machine.cancelDevice(id));capture.cancel(ids)
        val inFlight=deferred.values.mapTo(HashSet()){it.input.stroke}
        ids.filterNot{it in inFlight}.forEach(capture::end)
        deferred.entries.forEach{entry->if(entry.value.input.deviceId==id)entry.setValue(entry.value.copy(input=entry.value.input.copy(canceled=true),end=true))}
        // Deferred native frames still own their paired callback. Do not discard their gate hold.
        pressed.entries.removeAll {it.key.device==id && it.value.quarantinedPairs==0}
        capturedMouse.keys.filter{(it shr 32).toInt()==id}.forEach(::endPointer)
        mouse.remove(id);devices=devices-id
        if(::replay.isInitialized)replay.cancelDevice(id)
        schedule()
    } } }
    private fun display(event:InputEvent)=(inputDisplay?.invoke(event) as? Int ?: 0).coerceAtLeast(0)
    private fun eventKey(event:KeyEvent)=EventKey(event.deviceId,event.keyCode,event.eventTime,event.downTime,event.action,event.repeatCount)
    private fun side(event:KeyEvent)=event.isFromSource(InputDevice.SOURCE_MOUSE) && (event.keyCode==KeyEvent.KEYCODE_BACK || event.keyCode==KeyEvent.KEYCODE_FORWARD)
    private fun token(event:KeyEvent)=if(mouseNeeded && side(event))0x10000 or if(event.keyCode==KeyEvent.KEYCODE_BACK)8 else 16 else event.keyCode
    private fun snapshot(token:Int,down:Boolean,event:InputEvent,time:Long,id:Long,repeat:Boolean=false,canceled:Boolean=false):KeyGestureMachine.Input {
        val d=devices[event.deviceId] ?: KeyInputEnvironment.Device(false,"")
        return KeyGestureMachine.Input(token,down,time,id,event.deviceId,display(event),d.internal,d.descriptor,repeat,canceled,interactive,unlocked)
    }
    private fun reserve(token:Int,input:KeyGestureMachine.Input): Boolean {
        val rows=interceptors[token].orEmpty().filter {row->
            val c=row.config
            (c.screen==KeyScreen.ANY || input.interactive && (c.screen!=KeyScreen.UNLOCKED || input.unlocked)) &&
                (if(c.deviceMode==KeyDeviceMode.SAME_DEVICE)"" else if(input.mouse)c.mouseDevice else c.keyboardDevice).let {it.isBlank() || it==input.descriptor || it=="internal" && input.internal && !input.mouse}
        }
        if(rows.isEmpty())return false
        val max=KeyTriggers.MAX_CAPTURE_MS
        return capture.reserve(input.stroke,input.time+max,if(rows.any{it.config.windowChange==KeyWindowChange.CANCEL})KeyWindowChange.CANCEL else KeyWindowChange.REPLAY)
    }
    private fun orderedInput(device:Int,display:Int):Boolean {
        if(!filterNeeded)return false
        if(::replay.isInitialized && replay.pending()!=0)return true
        val internal=devices[device]?.internal==true
        return pressed.any { (key,stroke)->key.display==display &&
            (key.device==device || internal && devices[key.device]?.internal==true) && capture.tracked(stroke.id) }
    }
    private fun beforeQueue(chain:XposedInterface.Chain):Any? {
        if(chain.thisObject!==platform.service || replaying.get() || !readiness)return chain.proceed()
        val event=chain.getArg(0) as? KeyEvent ?: return chain.proceed()
        if(event.action!=KeyEvent.ACTION_DOWN && event.action!=KeyEvent.ACTION_UP)return chain.proceed()
        var hold=false
        guarded {synchronized(lock) {
            if(!stillCurrent()) {machine.clear();capture.cancelAll()}
            val token=token(event)
            val display=display(event)
            // Retirement keeps only the physical tails already owned by this source. It must
            // not expose an UP/repeat after swallowing its DOWN, or admit another gesture.
            if(closed && pressed[Physical(event.deviceId,display,token)]?.let{capture.tracked(it.id)}!=true)return@synchronized
            val ordered=orderedInput(event.deviceId,display)
            if(!machine.interested(token) && !(mouseNeeded && side(event) && machine.interested(event.keyCode)) && !ordered &&
                pressed.keys.none{it.device==event.deviceId && it.token==token})return@synchronized
            val key=Physical(event.deviceId,display,token)
            val isDown=event.action==KeyEvent.ACTION_DOWN
            val stroke=pressed[key] ?: if(isDown && event.repeatCount==0 && pressed.size<128)
                Stroke(serial.incrementAndGet(),event.downTime).also{pressed[key]=it} else return@synchronized
            if(event.downTime!=stroke.downTime && !side(event))return@synchronized
            val input=snapshot(token,isDown,event,event.eventTime,stroke.id,event.repeatCount>0,event.isCanceled || stroke.canceled)
            val flags=chain.getArg(1) as Int
            // Native injectInputEvent invokes policy but never the filter. Observe injected keys;
            // only physical notifyKey inputs have the paired-filter ownership contract.
            val canHold=filterNeeded && flags and KeyInputContracts.POLICY_INJECTED==0
            if(isDown && event.repeatCount==0 && !stroke.canceled && stillCurrent() && !overloaded && canHold) {
                if(replay.pending()+capture.retained+deferred.size<512){
                    reserve(token,input)
                    if(mouseNeeded && side(event))reserve(event.keyCode,input.copy(token=event.keyCode,sourceMouse=true))
                }
                else {capture.restoreAll();eventDrops.incrementAndGet()}
            }
            // Never take over a release/repeat whose DOWN has already reached the system.
            // Such a partial stream cannot safely be retimed or canceled by this owner.
            if(ordered && canHold && !overloaded && isDown && event.repeatCount==0 && !capture.tracked(stroke.id))capture.passthrough(stroke.id)
            stroke.keyDown=isDown
            val tracked=canHold && capture.tracked(stroke.id)
            if(tracked && gate.enter()) {
                // This extra gate hold spans native's prequeue -> filter call, so source shutdown
                // cannot unhook or disable the filter in the middle of a held physical event.
                if(deferred.size<128)deferred[eventKey(event)]=Deferred(input,flags,!isDown,side(event) && mouseNeeded)
                else {stroke.quarantinedPairs++;overload()}
                hold=true
            }
            if(!hold && stillCurrent() && (!side(event) || !mouseNeeded))machine.feed(input)
            if(!hold && (!mouseNeeded || !side(event)))capture.reconcile(machine.claims(),event.eventTime)
            if(!isDown && !hold) {capture.end(stroke.id);pressed.remove(key)}
            schedule()
        } }
        return if(hold)0 else chain.proceed()
    }
    private fun filter(chain:XposedInterface.Chain):Any? {
        if(chain.thisObject!==platform.service || replaying.get())return chain.proceed()
        val event=chain.getArg(0) as? InputEvent ?: return chain.proceed()
        var consume=false
        var paired=false
        try {
        filterGuarded {synchronized(lock) {
            if(event is KeyEvent) {
                val held=deferred.remove(eventKey(event))
                if(held==null){
                    // A hard admission failure quarantines the already-held physical stroke.
                    // Never expose its UP after suppressing its DOWN.
                    val key=Physical(event.deviceId,display(event),token(event));val stroke=pressed[key]
                    if(stroke!=null && stroke.quarantinedPairs>0){stroke.quarantinedPairs--;paired=true}
                    if(stroke?.canceled==true && capture.held(stroke.id)){
                        consume=true
                        if(event.action==KeyEvent.ACTION_UP){capture.end(stroke.id);if(stroke.quarantinedPairs==0)pressed.remove(key)}
                    }
                    if(stroke!=null && !stroke.keyDown && !stroke.mouseDown && stroke.quarantinedPairs==0){capture.end(stroke.id);pressed.remove(key)}
                    schedule()
                    return@synchronized
                }
                paired=true
                    // Buffer ownership must be established before claiming interception or
                    // accepting a gesture; a deadline cannot overtake this paired callback.
                    consume=true
                    if(!capture.buffer(event,setOf(held.input.stroke),event.eventTime,held.flags,true))overload()
                    if(!closed && stillCurrent() && !held.side)machine.feed(held.input)
                    if(!held.side)capture.reconcile(machine.claims(),event.eventTime)
                    if(held.end) {
                        val key=Physical(event.deviceId,display(event),token(event));val stroke=pressed[key]
                        if(stroke?.mouseDown!=true) {capture.end(held.input.stroke);if(stroke?.quarantinedPairs==0)pressed.remove(key)}
                    }
            } else if(event is MotionEvent && mouseNeeded && readiness &&
                (event.isFromSource(InputDevice.SOURCE_MOUSE) || event.isFromSource(InputDevice.SOURCE_STYLUS))) {
                val device=event.deviceId;val display=display(event);val pointer=pointerKey(device,display)
                if(closed && pointer !in capturedMouse)return@synchronized
                if(event.buttonState==0 && !mouse.hasButtons(device,display) && pointer !in capturedMouse)return@synchronized
                val previousButtons=mouse.buttons(device,display)
                val change=mouse.update(device,display,event.buttonState,event.x,event.y,event.actionButton,
                    when(event.actionMasked){MotionEvent.ACTION_BUTTON_PRESS->true;MotionEvent.ACTION_BUTTON_RELEASE->false;else->null},nextStroke)
                if(change.transitions.isEmpty() && change.dragged.isEmpty() && pointer !in capturedMouse && event.actionMasked!=MotionEvent.ACTION_CANCEL)return@synchronized
                val translated=change.transitions.flatMap {t->
                    val key=Physical(device,display,0x10000 or t.button)
                    val stroke=pressed[key] ?: Stroke(t.stroke,event.downTime).also {pressed[key]=it}
                    stroke.mouseDown=t.down
                    val alias=when(t.button){8->KeyEvent.KEYCODE_BACK;16->KeyEvent.KEYCODE_FORWARD;else->null}
                    val input=snapshot(key.token,t.down,event,event.eventTime,stroke.id,canceled=stroke.canceled).copy(alternativeToken=alias ?: 0)
                    if(t.down && !stroke.canceled && stillCurrent() && !overloaded){
                        reserve(key.token,input);if(alias!=null)reserve(alias,input.copy(token=alias))
                    }
                    if(alias==null)listOf(input)else listOf(input,input.copy(token=alias,sourceMouse=true,alternativeToken=input.token))
                }
                val ids=HashSet<Long>()
                translated.forEach{ids.add(it.stroke)}
                pressed.forEach{(key,stroke)->if(key.device==device && key.display==display && stroke.mouseDown)ids.add(stroke.id)}
                if(pointer !in capturedMouse && ids.any(capture::tracked)){
                    val session=PointerCapture(serial.incrementAndGet())
                    capture.passthrough(session.sentinel);capturedMouse[pointer]=session
                }
                if(pointer in capturedMouse)ids.forEach {id->if(!capture.tracked(id))capture.passthrough(id)}
                capturedMouse[pointer]?.let {session->
                    pressed.forEach{(key,stroke)->if(key.device==device && key.display==display && key.token and 0x10000!=0)
                        rememberButton(session,key.token and 0xffff,stroke.id)}
                    consume=true
                    if(!capture.buffer(event,ids+session.sentinel,event.eventTime,chain.getArg(1) as Int,false,session.buttons,previousButtons))overload()
                }
                if(change.dragged.isNotEmpty() || event.actionMasked==MotionEvent.ACTION_CANCEL) {
                    val related=machine.claims().filter {claim->claim.strokes.any(ids::contains)}.flatMapTo(HashSet()){it.strokes}+ids
                    machine.cancel(related);capture.restore(related)
                    pressed.values.forEach{if(it.id in related)it.canceled=true}
                } else if(stillCurrent())machine.feedBatch(translated)
                capture.reconcile(machine.claims(),event.eventTime)
                if(mouse.buttons(device,display)==0 && event.actionMasked!=MotionEvent.ACTION_BUTTON_RELEASE)endPointer(pointer)
                translated.filter{!it.down && it.token and 0x10000!=0}.forEach { input->
                    val key=Physical(input.deviceId,input.displayId,input.token);val stroke=pressed[key]
                    if(stroke?.keyDown!=true){capture.end(input.stroke);pressed.remove(key)}
                }
                if(event.actionMasked==MotionEvent.ACTION_CANCEL){
                    val ended=pressed.filterKeys{it.device==device && it.display==display && it.token and 0x10000!=0}
                    ended.forEach{(key,stroke)->capture.cancel(setOf(stroke.id));if(!stroke.keyDown){capture.end(stroke.id);pressed.remove(key)}}
                    mouse.remove(device);endPointer(pointer)
                }
            }
            schedule()
        } }
        if(consume) {recycle.invoke(event);return false}
        return chain.proceed()
        } finally {if(paired)leaveGate()}
    }
    private fun schedule() {
        if(overloaded && pressed.isEmpty() && capturedMouse.isEmpty() && (!::replay.isInitialized || replay.idle()))overloaded=false
        val due=if(!closed && deferred.isEmpty())listOfNotNull(machine.nextDeadline(),capture.nextDeadline()).minOrNull() else null
        if(due!=scheduledAt) {handler.removeCallbacks(timer);scheduledAt=due;due?.let {handler.postAtTime(timer,it)}}
        val requested=if(!interactive && due!=null)due else 0L
        if(requested!=desiredWake) {desiredWake=requested;requestWake()}
        pauseWhenDrained()
    }
    private fun physicalInputHeld()=inputUserValid && (capturedMouse.isNotEmpty() ||
        pressed.values.any {capture.tracked(it.id) || it.quarantinedPairs>0})
    /** Only actual releases/device removal complete physical retirement; no timeout polling. */
    private fun pauseWhenDrained(){
        if(closed && (!::capture.isInitialized || !physicalInputHeld()) && deferred.isEmpty()){
            gate.pause();if(gate.active==0L)drained.complete(Unit)
        }
    }
    private val wakePosted=java.util.concurrent.atomic.AtomicBoolean()
    private fun requestWake() {
        if(wakePosted.compareAndSet(false,true))handler.post {
            wakePosted.set(false)
            val until=synchronized(lock) {if(closed || interactive || scheduledAt==null)0L else minOf(requireNotNull(scheduledAt)+50,SystemClock.uptimeMillis()+KeyTriggers.MAX_CAPTURE_MS)}
            try {
                if(until==0L) {environment.releaseWake();wakeUntil=0}
                else if(until>wakeUntil || !environment.wakeHeld) {wakeUntil=until;environment.acquireWake((until-SystemClock.uptimeMillis()).coerceAtLeast(1))}
            } catch(t:Throwable) {reportFailure(t)}
        }
    }
    /** Called synchronously at USER_SWITCHED delivery, before asynchronous source cleanup. */
    fun invalidateUser() {inputUserValid=false;synchronized(lock){machine.clear();if(::capture.isInitialized)capture.abortAll();pressed.values.forEach{it.canceled=true};if(::replay.isInitialized)replay.cancel();if(::handler.isInitialized)schedule()}}
    private fun cancelPending() {machine.clear();capture.close();mouse.clear();pressed.clear();check(deferred.isEmpty());capturedMouse.clear();if(::replay.isInitialized)replay.cancel()}
    fun idle()=synchronized(lock) {if(!::capture.isInitialized)return@synchronized gate.active==0L;machine.snapshot().let {it.pressed==0 && it.pending==0 && it.trials==0} && !physicalInputHeld() && capture.retained==0 && deferred.isEmpty() && (!::replay.isInitialized || replay.idle())}
    fun counters()=mapOf("按键回调失败" to callbackFailures.get(),"按键派发丢弃" to eventDrops.get(),"按键状态溢出" to machine.overflows,
        "按键输入缓冲溢出" to if(::capture.isInitialized)capture.overflow else 0,"按键回放拒绝" to if(::replay.isInitialized)replay.rejected else 0)
    override fun close() {
        synchronized(lock){
            if(!closed){
                closed=true;machine.clear()
                if(::capture.isInitialized){capture.cancelAll();pressed.values.forEach{it.canceled=true};pressed.entries.removeAll{!capture.tracked(it.value.id) && it.value.quarantinedPairs==0}}
                if(::replay.isInitialized)replay.cancel()
                if(::handler.isInitialized){handler.removeCallbacks(timer);scheduledAt=null;desiredWake=0;requestWake()}
            }
            pauseWhenDrained()
            // Keep the owner and its filter until the physical tail is seen. The control
            // worker retries on this completion notification, never blocks on a held key.
            if(!gate.accepting && gate.active==0L)drained.complete(Unit)
            if(gate.accepting)throw KeyInputDrainPending(drained)
        }
        var failure:Throwable?=null
        fun attempt(work:()->Unit) {try{work()}catch(t:Throwable){if(failure==null)failure=t else failure!!.addSuppressed(t)}}
        attempt {drained.get(2,TimeUnit.SECONDS)}
        if(failure!=null)throw requireNotNull(failure)
        attempt {synchronized(lock) {if(::capture.isInitialized)cancelPending();if(::handler.isInitialized)handler.removeCallbacks(timer);scheduledAt=null}}
        attempt {if(registeredReceiver){environment.unregisterReceiver(receiver);registeredReceiver=false}}
        attempt {if(registeredDevices){environment.unregisterDevices(deviceListener);registeredDevices=false}}
        attempt {if(::replay.isInitialized){replay.close();replay.awaitClosed()}}
        if(failure!=null)throw requireNotNull(failure)
        attempt {if(filterLease)platform.withFilterLock {
            filterLease=false
            try {platform.enable(platform.externalFilterEnabled())}
            catch(t:Throwable){filterLease=true;throw t}
        }}
        // A failed native release retains this owner and its lease Hook for a later explicit retry.
        if(failure!=null)throw requireNotNull(failure)
        attempt {handles.close()}
        // Failed handles stay owned and block retirement. They see closed=true and preserve input.
        if(failure!=null)throw requireNotNull(failure)
        attempt {if(::handler.isInitialized)handler.removeCallbacksAndMessages(null);replayHandler?.removeCallbacksAndMessages(null)
            if(::timingThread.isInitialized){timingThread.quitSafely();timingThread.join(2000);check(!timingThread.isAlive){"key_deadline_worker_busy"}}
            replayThread?.quitSafely();replayThread?.join(2000);check(replayThread?.isAlive!=true){"key_replay_worker_busy"}}
        attempt {environment.releaseWake()}
        devices=emptyMap();failure?.let{throw it}
    }
}
