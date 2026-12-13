package com.hewei.hukori.validation

import android.content.Context
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.*
import kotlinx.serialization.json.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object FlowRuntimeBenchmark {
    fun run(context:Context):JSONObject {
        val rows=JSONArray()
        var completion=CountDownLatch(1)
        var result:ExecutionRecord?=null
        val host=LocalRuntimeHost(context,ShellExecutor())
        val engine=RuleEngine("独立分支整链计时",host=host,changed={if(it.status!=RunStatus.RUNNING){result=it;completion.countDown()}},configureHandlers={h->
            h.register("bench.condition",ActionHandler { n,_,_->n.configuration["hit"]==JsonPrimitive(true) },ConditionHandler{it==true})
            h.register("bench.action",ActionHandler { _,_,_->true },ConditionHandler{it==true})
        })
        try {
            for(count in listOf(1,8,32,64))for(position in listOf(0,count/2,count-1,-1).distinct()) {
                val branches=List(count) { index ->
                    val predicate=ScriptNode(provider="bench.condition",configuration=mapOf("hit" to JsonPrimitive(index==position)))
                    FlowBranch(condition=FlowCondition(node=predicate),block=FlowBlock(listOf(ScriptNode(provider="bench.action"))))
                }
                val spec=FlowSpec(branches=branches,fallback=FlowBlock(listOf(ScriptNode(provider="bench.action"))))
                val node=ScriptNode(provider=FlowCapabilities.SWITCH,configuration=FlowCapabilities.config(spec))
                val rule=RuleDefinition(hook=null,actions=listOf(node))
                val samples=LongArray(100)
                val preparations=LongArray(100)
                repeat(120) { i ->
                    // A terminal record can precede worker retirement. Separate rule identities
                    // preserve SkipNew's production contract without polling or retrying a sample.
                    val iteration=rule.copy(id="${rule.id}:$i")
                    val began=System.nanoTime();engine.prepareRule(iteration);val prepare=System.nanoTime()-began
                    completion=CountDownLatch(1)
                    try {
                        engine.run(iteration)
                        check(completion.await(10,TimeUnit.SECONDS))
                        val r=requireNotNull(result)
                        check(r.status==RunStatus.SUCCESS){r.error.orEmpty()}
                        if(i>=20) { samples[i-20]=requireNotNull(r.runtimeDurationNs);preparations[i-20]=prepare }
                    } finally { engine.forgetRule(iteration.id) }
                }
                samples.sort();preparations.sort()
                rows.put(JSONObject().put("cases",count).put("position",position).put("samples",100)
                    .put("prepare_p50_ns",preparations[50]).put("prepare_p95_ns",preparations[95]).put("prepare_p99_ns",preparations[99])
                    .put("p50_ns",samples[50]).put("p95_ns",samples[95]).put("p99_ns",samples[99]))
            }
        } finally {engine.close();check(engine.awaitClosed(5000));host.close()}
        return JSONObject().put("scope","production engine, queue through terminal record, prepared conditions and actions with pure native fixtures; each submission uses a unique rule ID and is prepared before timing; no device effects; not a ShortX comparison").put("rows",rows)
    }
}
