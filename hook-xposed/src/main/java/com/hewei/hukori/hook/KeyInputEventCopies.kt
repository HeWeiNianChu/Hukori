package com.hewei.hukori.hook

import android.os.SystemClock
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent

/** Owned replay events. Hidden metadata is resolved once, never discovered in the input callback. */
internal class KeyInputEventCopies {
    private val inputDisplay=runCatching {InputEvent::class.java.getMethod("getDisplayId")}.getOrNull()
    private val setDisplay=runCatching {InputEvent::class.java.getMethod("setDisplayId",Integer.TYPE)}.getOrNull()
    private val cursorX=runCatching {MotionEvent::class.java.getMethod("getXCursorPosition")}.getOrNull()
    private val cursorY=runCatching {MotionEvent::class.java.getMethod("getYCursorPosition")}.getOrNull()
    // Intentional Hook/framework contract lookup; existing preparation failure/optional handling stays active.
    @android.annotation.SuppressLint("BlockedPrivateApi")
    private val setCursor=runCatching {MotionEvent::class.java.getDeclaredMethod("setCursorPosition",java.lang.Float.TYPE,java.lang.Float.TYPE).apply{isAccessible=true}}.getOrNull()
    private val classification=runCatching {MotionEvent::class.java.getMethod("getClassification")}.getOrNull()
    private val classifiedObtain=if(classification==null)null else runCatching {MotionEvent::class.java.getMethod("obtain",
        java.lang.Long.TYPE,java.lang.Long.TYPE,Integer.TYPE,Integer.TYPE,
        Array<MotionEvent.PointerProperties>::class.java,Array<MotionEvent.PointerCoords>::class.java,
        Integer.TYPE,Integer.TYPE,java.lang.Float.TYPE,java.lang.Float.TYPE,
        Integer.TYPE,Integer.TYPE,Integer.TYPE,Integer.TYPE,Integer.TYPE,Integer.TYPE)}.getOrNull()
    fun display(event:InputEvent)=(inputDisplay?.invoke(event) as? Int ?: 0).coerceAtLeast(0)
    private fun keyCopy(event:KeyEvent,down:Long,time:Long,action:Int,flags:Int)=KeyEvent(down,time,action,event.keyCode,event.repeatCount,
        event.metaState,event.deviceId,event.scanCode,flags,event.source).also{setDisplay?.invoke(it,display(event))}
    fun retime(event:KeyEvent,offset:Long)=keyCopy(event,event.downTime+offset,event.eventTime+offset,event.action,event.flags)
    fun cancelled(event:KeyEvent)=keyCopy(event,event.downTime,SystemClock.uptimeMillis(),KeyEvent.ACTION_UP,event.flags or KeyEvent.FLAG_CANCELED)
    /** Cursor frames enter before dispatcher transforms/batching. Preserve coordinates, history,
     * cursor position, classification and display; only the replay clock is shifted. */
    fun retime(event:MotionEvent,offset:Long):MotionEvent {
        val count=event.pointerCount
        val properties=Array(count){i->MotionEvent.PointerProperties().also{event.getPointerProperties(i,it)}}
        val coords=Array(count){MotionEvent.PointerCoords()}
        val dx=event.x-event.rawX;val dy=event.y-event.rawY
        fun coordinates(history:Int){for(i in 0 until count){
            if(history<0)event.getPointerCoords(i,coords[i])else event.getHistoricalPointerCoords(i,history,coords[i])
            coords[i].x-=dx;coords[i].y-=dy
        }}
        val history=event.historySize
        coordinates(if(history>0)0 else -1)
        val first=if(history>0)event.getHistoricalEventTime(0)else event.eventTime
        val classification=classification?.invoke(event) as? Int ?: 0
        check(classification==0 || classifiedObtain!=null){"motion_classification_copy_unavailable"}
        val result=if(classifiedObtain!=null)classifiedObtain.invoke(null,event.downTime+offset,first+offset,event.action,count,properties,coords,
            event.metaState,event.buttonState,event.xPrecision,event.yPrecision,event.deviceId,event.edgeFlags,event.source,display(event),event.flags,classification) as MotionEvent
        else MotionEvent.obtain(event.downTime+offset,first+offset,event.action,count,properties,coords,
            event.metaState,event.buttonState,event.xPrecision,event.yPrecision,event.deviceId,event.edgeFlags,event.source,event.flags)
        try {
            if(history>0){
                for(i in 1 until history){coordinates(i);result.addBatch(event.getHistoricalEventTime(i)+offset,coords,event.metaState)}
                coordinates(-1);result.addBatch(event.eventTime+offset,coords,event.metaState)
            }
            result.offsetLocation(dx,dy)
            setDisplay?.invoke(result,display(event))
            if(cursorX!=null && cursorY!=null && setCursor!=null)setCursor.invoke(result,cursorX.invoke(event),cursorY.invoke(event))
            return result
        }catch(t:Throwable){result.recycle();throw t}
    }
}
