package com.hewei.hukori.runtime

import com.hewei.hukori.model.SystemControlPlan
import java.util.concurrent.atomic.AtomicBoolean

/** Platform methods run on the independent awake lane. Callbacks publish facts without blocking. */
interface KeepAwakePlatform {
    fun interactive():Boolean?
    fun subscribe(event:(Boolean?)->Unit):AutoCloseable
    fun acquire():AutoCloseable
    fun deadline(at:Long,event:()->Unit):AutoCloseable
}

class KeepAwakeController(private val platform:KeepAwakePlatform,now:()->Long,
    private val enqueue:(()->Unit)->Unit):AutoCloseable {
    private val state=KeepAwakeState(now)
    private val queued=AtomicBoolean()
    @Volatile private var source:AutoCloseable?=null
    @Volatile private var alarm:AutoCloseable?=null
    @Volatile private var held:AutoCloseable?=null
    @Volatile private var failure:Throwable?=null
    @Volatile private var alarmEpoch=0L
    fun snapshot()=state.snapshot()
    val idle get()=!state.snapshot().enabled && source==null && alarm==null && held==null && failure==null && !queued.get()
    private fun post() {
        if(!queued.compareAndSet(false,true))return
        try { enqueue {
            queued.set(false)
            try { reconcile() } catch(t:Throwable) {
                failure=t;state.disable()
                try { release() } catch(cleanup:Throwable) { t.addSuppressed(cleanup) }
            }
        } } catch(t:Throwable) { queued.set(false);failure=t;state.disable() }
    }
    private fun ensureSource() {
        if(source!=null)return
        val epoch=state.beginSource()
        try {
            source=try { platform.subscribe { on -> if(state.event(epoch,on))post() } }
                catch(t:ControlBindingFailure) { source=t.retained;throw t }
            state.initialize(epoch,platform.interactive())
        } catch(t:Throwable) { state.stopSource();throw t }
    }
    fun configure(plan:SystemControlPlan,token:RunToken) {
        token.check()
        val enable=plan.target { state.snapshot().enabled }
        if(!enable) { state.disable();release();return }
        try {
            if(failure!=null) { state.disable();release() }
            ensureSource();token.check();cancelAlarm()
            state.configure(true,plan.text("afterSleep")=="RESUME",if(plan.text("duration")=="TIMED")plan.int("seconds").toLong()*1000 else null)
            state.deadline()?.let { deadline ->
                val epoch=alarmEpoch
                alarm=try { platform.deadline(deadline) { if(epoch==alarmEpoch) { state.expire();post() } } }
                    catch(t:ControlBindingFailure) { alarm=t.retained;throw t }
            }
            token.check();reconcile();failure=null
        } catch(t:Throwable) { state.disable();try { release() } catch(cleanup:Throwable) { t.addSuppressed(cleanup) };throw t }
    }
    private fun reconcile() {
        state.expire()
        if(!state.snapshot().enabled) { state.disable();release();return }
        if(state.wantsLock()) {
            if(held==null)held=try { platform.acquire() } catch(t:ControlBindingFailure) { held=t.retained;state.setHeld(true);throw t }
            state.setHeld(true)
        } else { held?.close();held=null;state.setHeld(false) }
    }
    private fun cancelAlarm() { alarmEpoch++;alarm?.close();alarm=null }
    private fun release() {
        state.stopSource()
        var error:Throwable?=null
        fun clean(work:()->Unit) { try { work() } catch(t:Throwable) { if(error==null)error=t else error!!.addSuppressed(t) } }
        clean { held?.close();held=null;state.setHeld(false) }
        clean(::cancelAlarm)
        clean { source?.close();source=null }
        if(error!=null) { failure=error;throw error!! }
        failure=null
    }
    override fun close() { state.disable();release() }
}
