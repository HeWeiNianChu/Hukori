package com.hewei.hukori.validation;

import android.os.SystemClock;
import android.view.Display;
import org.json.JSONArray;
import org.json.JSONObject;
import static com.hewei.hukori.validation.CapabilityTextSystemChecks.*;

/** Immediate screen cases through the existing system runtime, with no display mutation here. */
final class CapabilityScreenTimeSystemChecks {
    static final String ON_SCOPE="owned-screen-on-v1", OFF_SCOPE="owned-screen-off-v1";
    static boolean accepts(String scope) { return ON_SCOPE.equals(scope)||OFF_SCOPE.equals(scope); }
    static int count(String scope) { return ON_SCOPE.equals(scope)?6:4; }
    final CapabilityTextSystemChecks.Run r;
    final boolean on;
    CapabilityScreenTimeSystemChecks(CapabilityTextSystemChecks.Run run) { r=run;on=ON_SCOPE.equals(r.scope); }
    int state() {
        int state=r.displayState();
        boolean knownOn=state==Display.STATE_ON||state==Display.STATE_ON_SUSPEND;
        boolean knownOff=state==Display.STATE_OFF||state==Display.STATE_DOZE||state==Display.STATE_DOZE_SUSPEND;
        check(on?knownOn:knownOff,"Observed logical display state does not match reviewed screen scope: "+state);
        return state;
    }
    JSONObject readNode() throws Exception { return node("system.screen.on_time.read","capScreen","mode","CONTINUOUS"); }
    long read(String name,long delay,long started) throws Exception {
        int before=state();
        JSONObject record=r.oneOwned(name,delay==0?array(readNode()):array(r.delay(delay),readNode()),new JSONArray(),"SUCCESS");
        long seconds=Long.parseLong(r.output(record,"capScreen"));int after=state();
        check(seconds>=0 && (on||seconds==0),"Wrong screen duration for observed state");
        r.controlRow(name,object("record",record,"displayBefore",before,"displayAfter",after,"seconds",seconds,
            "elapsedNanos",SystemClock.elapsedRealtimeNanos()-started));return seconds;
    }
    void condition(String name,long threshold,boolean expected,JSONObject waitRecord) throws Exception {
        int before=state();
        JSONObject result=r.oneOwned(name,array(readNode(),r.marker("screen-condition-ran")),
            array(node("system.screen.on_time.condition","capCondition","seconds",Long.toString(threshold))),expected?"SUCCESS":"NOT_MATCHED");
        int after=state();
        check(Boolean.toString(expected).equals(r.output(result,"capCondition")),"Wrong screen threshold result");
        check(expected?"screen-condition-ran".equals(r.output(result,"capOwned")):r.output(result,"capOwned")==null,"Wrong post-condition routing");
        if(expected)check(Long.parseLong(r.output(result,"capScreen"))>=threshold,"Condition matched before the threshold");
        JSONObject row=object("record",result,"displayBefore",before,"displayAfter",after,"threshold",threshold);
        if(waitRecord!=null)row.put("waitRecord",waitRecord);
        r.controlRow(name,row);
    }
    void run() throws Exception {
        check(accepts(r.scope),"Unexpected screen scope");
        long began=SystemClock.elapsedRealtimeNanos();
        long first=read("screen-immediate-read",0,began),second=read("screen-immediate-progress",1200,began);
        long elapsed=SystemClock.elapsedRealtimeNanos()-began;
        check(on?second>=first+1 && second-first<=elapsed/1_000_000_000L+1:first==0&&second==0,"Screen clock did not follow observed state");
        condition("screen-zero-threshold",0,on,null);
        if(on){
            long threshold=Math.addExact(second,2L);
            condition("screen-near-before",threshold,false,null);
            JSONObject wait=r.oneOwned("screen-near-wait",array(r.delay(2200)),new JSONArray(),"SUCCESS");
            condition("screen-near-after",threshold,true,wait);
        }
        condition("screen-high-threshold",9223372036854775L,false,null);
        r.report.put("screenBoundary","Logical Display states sampled around actual system time/condition calls; physical-panel commit precision, BOOT_TOTAL and performance are not attested");
    }
}
