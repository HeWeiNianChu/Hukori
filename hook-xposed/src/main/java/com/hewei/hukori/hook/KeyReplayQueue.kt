package com.hewei.hukori.hook

import android.os.Handler
import android.os.SystemClock
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import com.hewei.hukori.runtime.KeyInputCapture
import com.hewei.hukori.runtime.KeyPointerProjection
import com.hewei.hukori.runtime.KeyReplayBuffer
import com.hewei.hukori.runtime.KeyReplayDelivery
import java.util.concurrent.TimeUnit

/** The only worker allowed to restore policy/filter input, with owned stream cancellation. */
internal class KeyReplayQueue(handler:Handler,private val platform:KeyInputPort,
    private val enterReplay:(()->Unit)->Unit,private val currentUser:()->Boolean,
    filterEpoch:()->Long,available:()->Unit,private val failure:(Throwable)->Unit) : AutoCloseable {
    private val projection=KeyPointerProjection()
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    @android.annotation.SuppressLint("BlockedPrivateApi")
    private val setButtons=MotionEvent::class.java.getDeclaredMethod("setButtonState",Integer.TYPE).apply{isAccessible=true}
    private val setActionButton=MotionEvent::class.java.getDeclaredMethod("setActionButton",Integer.TYPE).apply{isAccessible=true}
    private val delivery=KeyReplayDelivery(object:KeyReplayDelivery.Port<InputEvent>{
        override fun prepare(frame:KeyInputCapture.Frame<InputEvent>,offset:Long):InputEvent? {
            val original=frame.event
            if(original is KeyEvent)return platform.retime(original,offset)
            original as MotionEvent
            val projected=if(frame.buttonStrokes.isNotEmpty())projection.project(original.deviceId,platform.display(original),original.actionMasked,
                original.buttonState,original.actionButton,frame.suppressedButtons,frame.initialButtons) ?: return null else null
            val event=platform.retime(original,offset)
            try {
                if(projected!=null){event.action=projected.action;setButtons.invoke(event,projected.buttons)}
                setActionButton.invoke(event,projected?.actionButton ?: original.actionButton)
                return event
            }catch(t:Throwable){event.recycle();throw t}
        }
        override fun state(event:InputEvent):KeyReplayDelivery.State?=when(event){
            is KeyEvent->KeyReplayDelivery.State(KeyReplayDelivery.Identity(event.deviceId,platform.display(event),event.keyCode),
                event.action==KeyEvent.ACTION_DOWN,event.action==KeyEvent.ACTION_UP)
            is MotionEvent->KeyReplayDelivery.State(KeyReplayDelivery.Identity(event.deviceId,platform.display(event),0,true),
                event.actionMasked==MotionEvent.ACTION_DOWN || event.actionMasked==MotionEvent.ACTION_BUTTON_PRESS,
                event.actionMasked==MotionEvent.ACTION_CANCEL || event.actionMasked==MotionEvent.ACTION_UP ||
                    event.actionMasked==MotionEvent.ACTION_HOVER_MOVE && event.buttonState==0)
            else->null
        }
        override fun copy(event:InputEvent)=copyInput(event)
        override fun cancelled(event:InputEvent):InputEvent=when(event){
            is KeyEvent->platform.cancelled(event)
            is MotionEvent->platform.retime(event,SystemClock.uptimeMillis()-event.eventTime).also {
                it.action=MotionEvent.ACTION_CANCEL;setButtons.invoke(it,0);setActionButton.invoke(it,0)
            }
            else->error("input_event_type_unsupported")
        }
        override fun release(event:InputEvent)=recycleInput(event)
        override fun policy(event:InputEvent,flags:Int)=platform.originalPolicy(event as KeyEvent,flags)
        override fun filter(event:InputEvent,flags:Int)=platform.originalFilter(copyInput(event),flags)
        override fun inject(event:InputEvent,flags:Int)=platform.injectFiltered(event,flags)
        override fun currentUser()=currentUser.invoke()
        override fun filterEpoch()=filterEpoch.invoke()
        override fun clearProjection()=projection.clear()
    })
    private val buffer=KeyReplayBuffer<InputEvent>(SystemClock::uptimeMillis,
        {at,work->check(handler.postAtTime(work,at)){"key_replay_handler_closed"}},handler::removeCallbacks,::recycleInput,
        {frame,offset,valid->enterReplay{delivery.send(frame,offset,valid)}},
        {enterReplay{delivery.balance()}},delivery::hasHeld,available,failure,
        deviceOf={it.deviceId},resetDevice={device->enterReplay{delivery.balance(device);projection.remove(device)}})
    val rejected get()=buffer.rejected
    fun offer(frames:List<KeyInputCapture.Frame<InputEvent>>)=buffer.offer(frames)
    fun pending()=buffer.pending()
    fun idle()=buffer.idle()
    fun awaitIdle(){buffer.whenIdle().get(2,TimeUnit.SECONDS)}
    fun cancel()=buffer.cancel()
    fun cancelDevice(device:Int)=buffer.cancelDevice(device)
    override fun close(){buffer.close()}
    fun awaitClosed(){buffer.terminated.get(2,TimeUnit.SECONDS)}
}

internal fun copyInput(event:InputEvent):InputEvent=when(event){
    is KeyEvent->KeyEvent(event)
    is MotionEvent->MotionEvent.obtain(event)
    else->error("input_event_type_unsupported")
}
internal fun recycleInput(event:InputEvent){if(event is MotionEvent)event.recycle()}
