package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class FlowRuntimeTest {
    private fun CapabilityHandlers.action(id:String,handler:ActionHandler)=register(id,handler,ConditionHandler { false })
    private fun c(value:Boolean)=FlowCondition(node=ScriptNode(language=Language.MVEL,source=value.toString()))
    private fun action(value:String,key:String="answer")=ScriptNode(language=Language.MVEL,source="'$value'",outputKey=key)
    private fun flow(spec:FlowSpec,provider:String=FlowCapabilities.SWITCH)=ScriptNode(provider=provider,configuration=FlowCapabilities.config(spec))
    private fun run(nodes:List<ScriptNode>,configure:(CapabilityHandlers)->Unit={}):ExecutionRecord {
        val done=CountDownLatch(1);var result:ExecutionRecord?=null
        RuleEngine("flow-test",changed={if(it.status!=RunStatus.RUNNING){result=it;done.countDown()}},configureHandlers=configure).use { e ->
            val r=RuleDefinition(hook=null,actions=nodes);e.prepareRule(r);e.run(r);assertTrue("execution timed out",done.await(10,TimeUnit.SECONDS))
        };return requireNotNull(result)
    }
    @Test fun elseIfSelectsExactlyOneAndDefaultRunsOnlyOnNoMatch() {
        val a=action("a");val b=action("b");val d=action("default")
        val spec=FlowSpec(branches=listOf(FlowBranch(condition=c(false),block=FlowBlock(listOf(a))),FlowBranch(condition=c(true),block=FlowBlock(listOf(b)))),fallback=FlowBlock(listOf(d)))
        val result=run(listOf(flow(spec,FlowCapabilities.IF)))
        assertEquals(result.error,RunStatus.SUCCESS,result.status);assertTrue(result.steps.any{it.nodeId==b.id});assertFalse(result.steps.any{it.nodeId in listOf(a.id,d.id)})
        val none=run(listOf(flow(spec.copy(branches=spec.branches.map{it.copy(condition=c(false))}))))
        assertTrue(none.steps.any{it.nodeId==d.id})
    }
    @Test fun allMatchesAreOrderedButNeverFallThroughToDefault() {
        val a=action("a");val b=action("b");val d=action("default")
        val spec=FlowSpec(policy=FlowPolicy.ALL,branches=listOf(FlowBranch(condition=c(true),block=FlowBlock(listOf(a))),FlowBranch(condition=c(true),block=FlowBlock(listOf(b)))),fallback=FlowBlock(listOf(d)))
        val result=run(listOf(flow(spec)))
        assertEquals(listOf(a.id,b.id),result.steps.filter{it.nodeId in listOf(a.id,b.id,d.id)}.map{it.nodeId})
        assertTrue(result.steps.first{it.nodeId==a.id}.branchPath.isNotEmpty())
    }
    @Test fun valueIndexPreservesDuplicatesStopAndInt64() {
        val a=action("a");val b=action("b")
        val spec=FlowSpec(mode=FlowMode.VALUE,policy=FlowPolicy.ALL,selector=JsonPrimitive(Long.MAX_VALUE),branches=listOf(
            FlowBranch(match=FlowMatch(value=JsonPrimitive(Long.MAX_VALUE)),block=FlowBlock(listOf(a)),stopAfterMatch=true),
            FlowBranch(match=FlowMatch(value=JsonPrimitive(Long.MAX_VALUE)),block=FlowBlock(listOf(b)))))
        val result=run(listOf(flow(spec)));assertEquals(result.error,RunStatus.SUCCESS,result.status)
        assertTrue(result.steps.any{it.nodeId==a.id});assertFalse(result.steps.any{it.nodeId==b.id})
    }
    @Test fun shortCircuitAndNestedGroupsDoNotEvaluateSkippedScripts() {
        val bad=FlowCondition(node=ScriptNode(language=Language.MVEL,source="throw new RuntimeException('skipped');"))
        val group=FlowCondition(children=listOf(c(true),FlowCondition(mode=ConditionMode.ALL,children=listOf(c(false),bad))),mode=ConditionMode.ANY)
        val result=run(listOf(flow(FlowSpec(branches=listOf(FlowBranch(condition=group,block=FlowBlock(listOf(action("ok")))))))))
        assertEquals(result.error,RunStatus.SUCCESS,result.status)
    }
    @Test fun parallelResultsMergeByDeclarationEvenWhenLaterWritesInitialValue() {
        val futures=ConcurrentHashMap<String,CompletableFuture<Any?>>()
        val entered=CountDownLatch(2)
        val block=FlowBlock(listOf(ScriptNode(id="a",provider="test.pending",outputKey="answer"),ScriptNode(id="b",provider="test.pending",outputKey="answer")),FlowExecution.PARALLEL)
        val worker=Thread { assertTrue(entered.await(5,TimeUnit.SECONDS));futures["b"]!!.complete("initial");futures["a"]!!.complete("changed") }.apply{start()}
        val tail=ScriptNode(language=Language.MVEL,source="answer",outputKey="finalAnswer")
        val result=run(listOf(action("initial"),flow(FlowSpec(branches=listOf(FlowBranch(condition=c(true),block=block)))),tail)) { h -> h.action("test.pending",ActionHandler { n,_,_ ->
            val f=CompletableFuture<Any?>();futures[n.id]=f;entered.countDown();PendingAction(f){f.cancel(false)}
        }) }
        worker.join(5000);assertEquals(result.error,RunStatus.SUCCESS,result.status);assertEquals("initial",result.steps.first{it.nodeId==tail.id}.output["finalAnswer"])
    }
    @Test fun parallelFailureCancelsPendingSiblingAndDoesNotRunDefault() {
        val entered=CountDownLatch(1);val cancelled=AtomicInteger();val marker=action("wrong")
        val wait=ScriptNode(provider="test.wait");val fail=ScriptNode(provider="test.fail")
        val result=run(listOf(flow(FlowSpec(branches=listOf(FlowBranch(condition=c(true),block=FlowBlock(listOf(wait,fail),FlowExecution.PARALLEL))),fallback=FlowBlock(listOf(marker)))))) { h ->
            h.action("test.wait",ActionHandler { _,_,_->entered.countDown();PendingAction(CompletableFuture()){cancelled.incrementAndGet()} })
            h.action("test.fail",ActionHandler { _,_,_->check(entered.await(3,TimeUnit.SECONDS));error("expected") })
        }
        assertEquals(RunStatus.FAILED,result.status);assertEquals(1,cancelled.get());assertFalse(result.steps.any{it.nodeId==marker.id})
    }
    @Test fun parentDeadlineIncludesNestedPendingAction() {
        val cancelled=AtomicInteger()
        val node=flow(FlowSpec(branches=listOf(FlowBranch(condition=c(true),block=FlowBlock(listOf(ScriptNode(provider="test.wait"))))))).copy(timeoutMs=100)
        val result=run(listOf(node)){h->h.action("test.wait",ActionHandler{_,_,_->PendingAction(CompletableFuture()){cancelled.incrementAndGet()}})}
        assertEquals(result.error,RunStatus.TIMED_OUT,result.status);assertEquals(1,cancelled.get())
    }
    @Test fun nestedParallelContainersDoNotHoldLeafPermits() {
        val inner=flow(FlowSpec(branches=listOf(FlowBranch(condition=c(true),block=FlowBlock(List(6){action("ok")},FlowExecution.PARALLEL)))))
        val block=FlowBlock(List(6){NodeTree.newInstance(inner)},FlowExecution.PARALLEL)
        val outer=flow(FlowSpec(branches=listOf(FlowBranch(condition=c(true),block=block))))
        val result=run(listOf(outer));assertEquals(result.error,RunStatus.SUCCESS,result.status)
    }
    @Test fun unknownWholeReferenceFailsInsteadOfChoosingDefault() {
        val result=run(listOf(flow(FlowSpec(mode=FlowMode.VALUE,selector=JsonPrimitive("{missing}"),branches=listOf(FlowBranch(match=FlowMatch(value=JsonPrimitive("x"))))))))
        assertEquals(RunStatus.FAILED,result.status);assertTrue(result.error!!.contains("引用"))
    }
    @Test fun disabledBranchesDoNotCompileOrExecuteTheirChildren() {
        val disabled=FlowBranch(enabled=false,condition=c(true),block=FlowBlock(listOf(ScriptNode(source="var = ;"))))
        val enabled=FlowBranch(condition=c(true),block=FlowBlock(listOf(action("ok"))))
        val result=run(listOf(flow(FlowSpec(branches=listOf(disabled,enabled)))))
        assertEquals(result.error,RunStatus.SUCCESS,result.status)
    }
    @Test fun parallelLocalsMergeInListOrderAndKeepSharedGlobalsExplicit() {
        val create=ScriptNode(provider="variable.local.create",configuration=mapOf("name" to JsonPrimitive("counter"),"type" to JsonPrimitive("Int64"),"hasValue" to JsonPrimitive(true),"value" to JsonPrimitive(1)))
        fun update(value:Long)=ScriptNode(provider="variable.local.update",configuration=mapOf("name" to JsonPrimitive("counter"),"operation" to JsonPrimitive("Set"),"value" to JsonPrimitive(value)))
        val block=FlowBlock(listOf(update(2),update(1)),FlowExecution.PARALLEL)
        val read=ScriptNode(language=Language.MVEL,source="localVarOf$"+"counter",outputKey="finalLocal")
        val result=run(listOf(create,flow(FlowSpec(branches=listOf(FlowBranch(condition=c(true),block=block)))),read))
        assertEquals(result.error,RunStatus.SUCCESS,result.status);assertEquals("1",result.steps.first{it.nodeId==read.id}.output["finalLocal"])
    }
    @Test fun conditionFailureDoesNotReachDefaultAndSnapshotsRejectLiveObjects() {
        val bad=FlowCondition(node=ScriptNode(language=Language.MVEL,source="throw new RuntimeException('condition');"))
        val fallback=action("must not run")
        val result=run(listOf(flow(FlowSpec(branches=listOf(FlowBranch(condition=bad)),fallback=FlowBlock(listOf(fallback))))))
        assertEquals(RunStatus.FAILED,result.status);assertFalse(result.steps.any{it.nodeId==fallback.id})
        assertThrows(IllegalStateException::class.java){FlowSnapshot.data(mapOf("value" to Any()))}
        val cyclic=ArrayList<Any>();cyclic.add(cyclic)
        assertThrows(IllegalArgumentException::class.java){FlowSnapshot.data(mapOf("value" to cyclic))}
    }

    @Test fun parallelHookAndEventMapsAreDataOnlySnapshots() {
        val source=mutableListOf<Any?>("initial")
        val hook=mapOf("nested" to source)
        val snapshot=FlowSnapshot.data(mapOf("hook" to hook,"__hukori_event" to hook))
        source[0]="changed"
        for(key in listOf("hook","__hukori_event")) {
            val copied=(snapshot.getValue(key) as Map<*,*>)["nested"] as List<*>
            assertEquals(listOf("initial"),copied)
            @Suppress("UNCHECKED_CAST")
            assertThrows(UnsupportedOperationException::class.java) { (copied as MutableList<Any?>).add("bad") }
        }
        assertThrows(IllegalStateException::class.java) { FlowSnapshot.data(mapOf("hook" to mapOf("live" to Any()))) }
    }

}
