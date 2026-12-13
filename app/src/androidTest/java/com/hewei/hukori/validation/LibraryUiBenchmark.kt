package com.hewei.hukori.validation

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.accessibility.AccessibilityNodeInfo
import com.hewei.hukori.HukoriApplication
import com.hewei.hukori.model.*
import com.hewei.hukori.store.StoreFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** App-owned dataset. Accessibility observation latency is separate from actual frame durations. */
object LibraryUiBenchmark {
    @JvmStatic fun run(runner:Instrumentation,args:Bundle) {
        check(runner.targetContext.packageName=="com.hewei.hukori.backendtest")
        val result=JSONObject();var success=false
        try {
            val engine=requireNotNull(args.getString("engine"));require(engine in StoreFactory.engines)
            if(args.getString("mode")=="select") {
                check(runner.targetContext.getSharedPreferences("owned-benchmark",0).edit().putString("engine",engine).commit())
                result.put("selected_for_next_process",engine);success=true
            }else {
                val repo=(runner.targetContext.applicationContext as HukoriApplication).repository
                if(repo.allCards(1).none{it.id=="owned-ui-9999"}) {
                    for(start in 0 until 10000 step 500)repo.saveRules((start until start+500).map{i->RuleDefinition(id="owned-ui-$i",name="UI rule $i",hook=null,enabled=false,order=i.toLong(),actions=listOf(ScriptNode(id="owned-ui-script-$i",source="'${"x".repeat(if(i%10==0)8192 else 1024)}';")))})
                }
                val frames=java.util.concurrent.CopyOnWriteArrayList<Long>();val launches=JSONArray()
                fun nodes(n:AccessibilityNodeInfo?):List<AccessibilityNodeInfo> = if(n==null)emptyList()else listOf(n)+(0 until n.childCount).flatMap{nodes(n.getChild(it))}
                repeat(5){
                    val began=SystemClock.elapsedRealtimeNanos()
                    val activity=runner.startActivitySync(runner.targetContext.packageManager.getLaunchIntentForPackage(runner.targetContext.packageName)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    val listener=android.view.Window.OnFrameMetricsAvailableListener{_,metrics,_->frames.add(metrics.getMetric(FrameMetrics.TOTAL_DURATION))}
                    runner.runOnMainSync{activity.window.addOnFrameMetricsAvailableListener(listener,Handler(Looper.getMainLooper()))}
                    val deadline=SystemClock.elapsedRealtime()+15000;var visible=false
                    while(SystemClock.elapsedRealtime()<deadline){val tree=nodes(runner.uiAutomation.rootInActiveWindow)
                        if(tree.any{it.text?.toString()?.startsWith("UI rule ")==true}){visible=true;break}
                        tree.firstOrNull{it.text?.toString()=="一键指令"}?.let{var n=it;while(!n.isClickable&&n.parent!=null)n=n.parent;n.performAction(AccessibilityNodeInfo.ACTION_CLICK)}
                        Thread.sleep(20)
                    }
                    check(visible){"no rendered library row"};launches.put(SystemClock.elapsedRealtimeNanos()-began)
                    repeat(5){nodes(runner.uiAutomation.rootInActiveWindow).firstOrNull{it.isScrollable}?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);Thread.sleep(100)}
                    runner.runOnMainSync{activity.window.removeOnFrameMetricsAvailableListener(listener);activity.finish()};runner.waitForIdleSync()
                }
                result.put("engine",engine).put("count",10000).put("activity_to_accessible_row_ns",launches).put("frame_total_ns",JSONArray(frames))
                    .put("measurement","activity start to accessible visible row includes 20ms observation granularity; frame durations captured after activity return; warm process; not kernel-cold")
                success=true
            }
        }catch(e:Throwable){result.put("error",android.util.Log.getStackTraceString(e))}
        result.put("passed",success)
        val file=File(runner.targetContext.getExternalFilesDir(null),"library-ui-${args.getString("engine")}-${System.currentTimeMillis()}.json")
        file.writeText(result.toString())
        runner.finish(if(success)Activity.RESULT_OK else Activity.RESULT_CANCELED,Bundle().apply{putString("file",file.path);putString("stream","HUKORI_LIBRARY_UI passed=$success")})
    }
}
