package com.hewei.hukori.runtime

import com.hewei.hukori.model.SystemControlPlan

/** Configuration and acquired resources are distinct. Clock is elapsedRealtime, including sleep. */
data class AwakeSnapshot(val enabled:Boolean,val active:Boolean,val ready:Boolean=true) {
    fun matches(plan:SystemControlPlan):Boolean {
        if(plan.text("awakeKind")=="ACTIVE" && !ready)throw CapabilityUnavailable("常亮屏幕来源尚未就绪")
        return plan.state(if(plan.text("awakeKind")=="ACTIVE")active else enabled)
    }
}
class KeepAwakeState(private val now:()->Long) {
    private var enabled=false
    private var resume=false
    private var until:Long?=null
    private var interactive:Boolean?=null
    private var held=false
    private var ready=false
    private var initialized=false
    private var source=0L
    private var revision=0L
    @Synchronized fun beginSource():Long { source++;revision=0;initialized=false;ready=false;interactive=null;return source }
    @Synchronized fun initialize(epoch:Long,baseline:Boolean?) { if(epoch!=source)return;if(revision==0L)interactive=baseline;initialized=true;ready=interactive!=null }
    @Synchronized fun event(epoch:Long,on:Boolean?):Boolean {
        if(epoch!=source)return false
        revision++;interactive=on;ready=initialized && on!=null
        if(on==false && enabled && !resume)enabled=false
        expire();return true
    }
    @Synchronized fun configure(enable:Boolean,retain:Boolean,duration:Long?) {
        enabled=enable;resume=retain;until=if(enable && duration!=null)Math.addExact(now(),duration) else null
    }
    @Synchronized fun setHeld(value:Boolean) { held=value }
    @Synchronized fun expire() { if(until?.let { now()>=it }==true)enabled=false }
    @Synchronized fun disable() { enabled=false;until=null }
    @Synchronized fun stopSource() { source++;initialized=false;ready=false;interactive=null }
    @Synchronized fun deadline():Long?=until.takeIf { enabled }
    @Synchronized fun wantsLock():Boolean { expire();return enabled && ready && interactive==true }
    @Synchronized fun snapshot():AwakeSnapshot {
        val effective=enabled && (until==null || now()<until!!)
        return AwakeSnapshot(effective,held && ready && interactive==true,ready || (!effective && !held))
    }
}
