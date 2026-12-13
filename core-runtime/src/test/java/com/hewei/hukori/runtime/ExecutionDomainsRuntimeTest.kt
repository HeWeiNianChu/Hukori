package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class ExecutionDomainsRuntimeTest {
    private fun action(value:String,key:String="value")=ScriptNode(language=Language.MVEL,source="'$value'",outputKey=key)
    private fun scope(nodes:List<ScriptNode>,mode:FlowExecution=FlowExecution.PARALLEL)=ScriptNode(provider=ExecutionDomains.ACTION,
        configuration=ExecutionDomains.config(ExecutionDomainSpec(execution=mode,actions=nodes)))
    private fun conditions(nodes:List<ScriptNode>,mode:FlowExecution=FlowExecution.PARALLEL,combine:ConditionMode=ConditionMode.ALL)=
        ScriptNode(provider=ExecutionDomains.CONDITION,configuration=ExecutionDomains.config(ExecutionDomainSpec(execution=mode,
            condition=FlowCondition(mode=combine,children=nodes.map { FlowCondition(node=it) }))))
    private fun run(rule:RuleDefinition,handlers:(CapabilityHandlers)->Unit={}):ExecutionRecord {
        val done=LinkedBlockingQueue<ExecutionRecord>()
        val retired=CountDownLatch(1)
        RuleEngine("domains-test",changed={if(it.status!=RunStatus.RUNNING)done.offer(it)},configureHandlers=handlers).use { engine ->
            engine.prepareRule(rule);engine.run(rule,retirementLease=AutoCloseable {retired.countDown()})
            val result=requireNotNull(done.poll(10,TimeUnit.SECONDS)) { "run timed out" }
            assertTrue("actual run did not retire",retired.await(10,TimeUnit.SECONDS))
            return result
        }
    }
    private fun CapabilityHandlers.registerTest(id:String,action:ActionHandler)=register(id,action,ConditionHandler { it as Boolean })
    @Test fun notificationCallbackDomainIsolatesDataWithoutCopyingEngineSteps() {
        val terminal=LinkedBlockingQueue<ExecutionRecord>()
        val retired=CountDownLatch(1)
        LocalRuntimeHost(null,ShellExecutor()).use { host ->
            val owner=RuleDefinition(hook=null,actions=listOf(action("parent")))
            host.update { it.copy(rules=listOf(owner)) }
            val child=ScriptNode(language=Language.MVEL,source="notificationReply + ':' + hook.notificationKey",outputKey="answer")
            val callbacks=listOf(DialogActionStep(node=scope(listOf(child,action("sibling")))))
            val publication=NotificationPublication(NotificationHandle(0,owner.id,"notice","owned-key",NotificationPublisher.APP),NotificationSpec())
            RuleEngine("domain-notification",host=host,changed={if(it.status!=RunStatus.RUNNING)terminal.offer(it)}).use { engine ->
                engine.runNotificationCallbacks(publication,callbacks,"reply",AutoCloseable{retired.countDown()})
                val result=requireNotNull(terminal.poll(10,TimeUnit.SECONDS))
                assertEquals(result.error,RunStatus.SUCCESS,result.status)
                assertEquals("reply:owned-key",result.steps.first {it.nodeId==child.id}.output["answer"])
                assertTrue(retired.await(5,TimeUnit.SECONDS))
                engine.close();assertTrue(engine.awaitClosed(5000))
            }
        }
        assertThrows(IllegalStateException::class.java) { FlowSnapshot.data(mapOf("userObject" to Any())) }
    }
    @Test fun concurrentChildrenAwaitAllAndMergeByDeclarationOrder() {
        val both=CountDownLatch(2);val futures=ConcurrentHashMap<String,CompletableFuture<Any?>>()
        val a=ScriptNode(id="first",provider="test.pending",outputKey="answer")
        val b=a.copy(id="second")
        val completer=Executors.newSingleThreadExecutor()
        val job=completer.submit { assertTrue(both.await(5,TimeUnit.SECONDS));futures.getValue(b.id).complete("later");futures.getValue(a.id).complete("earlier") }
        try {
            val read=ScriptNode(language=Language.MVEL,source="answer",outputKey="result")
            val result=run(RuleDefinition(hook=null,actions=listOf(scope(listOf(a,b)),read))) { h ->
                h.registerTest("test.pending",ActionHandler { n,_,_-> val f=CompletableFuture<Any?>();futures[n.id]=f;both.countDown();PendingAction(f){f.cancel(false)} })
            }
            job.get(6,TimeUnit.SECONDS)
            assertEquals(result.error,RunStatus.SUCCESS,result.status)
            assertEquals("later",result.steps.first {it.nodeId==read.id}.output["result"])
        } finally {completer.shutdownNow()}
    }
    @Test fun nearestSequentialScopeOverridesParallelOuterAndOrdinaryBlocksInherit() {
        val first=action("first","a");val second=ScriptNode(language=Language.MVEL,source="a",outputKey="b")
        val inner=scope(listOf(first,second),FlowExecution.SEQUENTIAL)
        val result=run(RuleDefinition(hook=null,actions=listOf(scope(listOf(inner,action("sibling"))))))
        assertEquals(result.error,RunStatus.SUCCESS,result.status)
        assertEquals("first",result.steps.first {it.nodeId==second.id}.output["b"])
        val ordinary=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(
            FlowBranch(condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),block=FlowBlock(listOf(first,second),FlowExecution.SEQUENTIAL))))))
        val inherited=run(RuleDefinition(hook=null,actions=listOf(scope(listOf(ordinary)))))
        assertEquals(RunStatus.FAILED,inherited.status) // isolated sibling b cannot read a
    }
    @Test fun sequentialShortCircuitsAndParallelEvaluatesEveryCondition() {
        for(mode in FlowExecution.entries) {
            val calls=AtomicInteger()
            val children=listOf(ScriptNode(provider="test.false"),ScriptNode(provider="test.true"))
            val result=run(RuleDefinition(hook=null,conditions=listOf(conditions(children,mode)),actions=listOf(action("never")))) { h ->
                h.registerTest("test.false",ActionHandler{_,_,_->calls.incrementAndGet();false})
                h.registerTest("test.true",ActionHandler{_,_,_->calls.incrementAndGet();true})
            }
            assertEquals(result.error,RunStatus.NOT_MATCHED,result.status)
            assertEquals(if(mode==FlowExecution.SEQUENTIAL)1 else 2,calls.get())
        }
    }
    @Test fun unknownCannotBecomeSuccessfulNegationAndDisabledChildrenAreSkipped() {
        val unknown=ScriptNode(provider="test.unknown",invert=true)
        val result=run(RuleDefinition(hook=null,conditions=listOf(conditions(listOf(unknown)).copy(invert=true)))) { h ->
            h.registerTest("test.unknown",ActionHandler{_,_,_->throw CapabilityUnavailable("missing source")})
        }
        assertEquals(RunStatus.UNAVAILABLE,result.status)
        val disabled=ScriptNode(language=Language.MVEL,source="throw new RuntimeException('disabled')",enabled=false)
        val valid=run(RuleDefinition(hook=null,conditions=listOf(conditions(listOf(disabled,ScriptNode(language=Language.MVEL,source="true"))))))
        assertEquals(valid.error,RunStatus.SUCCESS,valid.status)
    }
    @Test fun ordinaryFlowDisabledConditionsStaySkippedInsideAndOutsideDomains() {
        for(nested in listOf(false,true)) {
            val inactive=ScriptNode(language=Language.MVEL,source="throw new RuntimeException('disabled root')",enabled=false)
            val child=action("kept")
            val flow=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(
                FlowBranch(condition=FlowCondition(children=listOf(FlowCondition(node=inactive,invert=true),
                    FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")))),block=FlowBlock(listOf(child)))))))
            val result=run(RuleDefinition(hook=null,actions=listOf(if(nested)scope(listOf(flow))else flow)))
            assertEquals(result.error,RunStatus.SUCCESS,result.status)
            assertFalse(result.steps.any {it.nodeId==inactive.id})
            assertEquals("kept",result.steps.first {it.nodeId==child.id}.output["value"])
        }
    }
    @Test fun nestedContainersDoNotConsumeLeafPermits() {
        val entered=CountDownLatch(4);val calls=AtomicInteger();val futures=CopyOnWriteArrayList<CompletableFuture<Any?>>()
        val leaves=List(4) { ScriptNode(provider="test.leaf") }
        val nested=scope(leaves.map { scope(listOf(scope(listOf(it)))) })
        val worker=Executors.newSingleThreadExecutor()
        val work=worker.submit { assertTrue(entered.await(5,TimeUnit.SECONDS));futures.forEach { it.complete(true) } }
        try {
            val result=run(RuleDefinition(hook=null,actions=listOf(nested))) { h ->
                h.registerTest("test.leaf",ActionHandler{_,_,_->calls.incrementAndGet();val f=CompletableFuture<Any?>();futures.add(f);entered.countDown();PendingAction(f){f.cancel(false)}})
            }
            work.get(6,TimeUnit.SECONDS);assertEquals(result.error,RunStatus.SUCCESS,result.status);assertEquals(4,calls.get())
        }finally{worker.shutdownNow()}
    }
    @Test fun parallelSnapshotRejectsCyclesAndSharesBudgetAcrossNestedCopies() {
        val cycle=HashMap<String,Any?>();cycle["self"]=cycle
        assertThrows(IllegalArgumentException::class.java) { FlowSnapshot.data(cycle) }
        val budget=FlowSnapshot.Budget();val value=mapOf("large" to "x".repeat(600_000))
        repeat(3) { FlowSnapshot.data(value,budget) }
        assertThrows(IllegalArgumentException::class.java) { FlowSnapshot.data(value,budget) }
    }
    @Test fun localCopyBudgetIsReservedBeforeAnyParallelChildStarts() {
        val calls=AtomicInteger()
        val result=run(RuleDefinition(hook=null,locals=mapOf("payload" to VariableValue("x".repeat(40_000))),
            actions=listOf(scope(List(64) {ScriptNode(provider="test.leaf")})))) { h ->
            h.registerTest("test.leaf",ActionHandler{_,_,_->calls.incrementAndGet();true})
        }
        assertEquals(RunStatus.FAILED,result.status)
        assertTrue(result.error.orEmpty().contains("快照"))
        assertEquals(0,calls.get())
    }
    @Test fun inlineCallbacksAndSynchronousCommandsInheritTheirNearestDomain() {
        for(commandCallback in listOf(false,true)) for(mode in FlowExecution.entries) {
            LocalRuntimeHost(null,ShellExecutor()).use { host ->
                val first=action("first","a")
                val second=ScriptNode(language=Language.MVEL,source="a",outputKey="b")
                val command=RuleDefinition(hook=null,actions=listOf(first,second))
                host.update {it.copy(rules=listOf(command))}
                val callbacks=if(commandCallback)listOf(DialogActionStep(commandId=command.id)) else
                    listOf(DialogActionStep(node=first),DialogActionStep(node=second))
                val spec=DialogSpec(buttons=listOf(DialogButton(actions=callbacks)))
                val dialog=ScriptNode(provider=DialogCapabilities.provider(spec.kind),configuration=DialogCapabilities.config(spec))
                val rule=RuleDefinition(hook=null,actions=listOf(scope(listOf(dialog),mode)))
                val done=LinkedBlockingQueue<ExecutionRecord>();val retired=CountDownLatch(1)
                RuleEngine("domain-callback",host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)},configureHandlers={ h ->
                    DialogRuntime.register(h,host,DialogPort { _,_,complete ->
                        complete(Result.success(DialogReply("confirmed","ok")));AutoCloseable{}
                    })
                }).use { engine ->
                    engine.prepareRule(rule);engine.run(rule,retirementLease=AutoCloseable {retired.countDown()})
                    val result=requireNotNull(done.poll(10,TimeUnit.SECONDS))
                    assertEquals("command=$commandCallback mode=$mode error=${result.error}",
                        if(mode==FlowExecution.SEQUENTIAL)RunStatus.SUCCESS else RunStatus.FAILED,result.status)
                    if(mode==FlowExecution.SEQUENTIAL)assertEquals("first",result.steps.first {it.nodeId==second.id}.output["b"])
                    assertTrue(retired.await(5,TimeUnit.SECONDS))
                    engine.close();assertTrue(engine.awaitClosed(5000))
                }
            }
        }
    }
    @Test fun cancellationRetainsResourcesUntilUninterruptibleScriptReturns() {
        val entered=CountDownLatch(1);val release=CompletableFuture<Unit>();val retired=CountDownLatch(1)
        val terminal=LinkedBlockingQueue<ExecutionRecord>()
        val delegate=LocalRuntimeHost(null,ShellExecutor())
        val host=object:RuntimeHost by delegate {
            override suspend fun onThreadSuspending(thread:ScriptThread,token:RunToken,block:()->Any?):Any? =
                kotlinx.coroutines.runInterruptible(kotlinx.coroutines.Dispatchers.IO) { onThread(thread,token,block) }
            override fun onThread(thread:ScriptThread,token:RunToken,block:()->Any?):Any? {
                entered.countDown();release.join();return block()
            }
        }
        val engine=RuleEngine("domains-cancel",host=host,changed={if(it.status!=RunStatus.RUNNING)terminal.offer(it)})
        try {
            val rule=RuleDefinition(hook=null,actions=listOf(scope(listOf(action("late")))))
            val id=engine.run(rule,retirementLease=AutoCloseable {retired.countDown()})
            assertTrue(entered.await(5,TimeUnit.SECONDS));engine.cancel(id)
            assertEquals(RunStatus.CANCELLED,terminal.poll(5,TimeUnit.SECONDS)?.status)
            assertEquals("retired before real script exit",1L,retired.count)
            assertFalse(engine.isIdleForReload())
            engine.close()
            assertFalse("close must await the actual script, not just its continuation pool",engine.awaitClosed(50))
            release.complete(Unit)
            assertTrue(retired.await(5,TimeUnit.SECONDS))
            assertTrue(engine.awaitClosed(5000))
        } finally {release.complete(Unit);engine.close();delegate.close()}
    }
    @Test fun fourLeavesRunAtOnceAndRemainderWaitWithoutHoldingContainerPermits() {
        val entered=LinkedBlockingQueue<CompletableFuture<Any?>>()
        val calls=AtomicInteger();val done=LinkedBlockingQueue<ExecutionRecord>();val retired=CountDownLatch(1)
        val active=AtomicInteger();val peak=AtomicInteger()
        fun finish(future:CompletableFuture<Any?>) { active.decrementAndGet();future.complete(true) }
        RuleEngine("domains-limit",changed={if(it.status!=RunStatus.RUNNING)done.offer(it)},configureHandlers={h->
            h.registerTest("test.limit",ActionHandler {_,_,_->
                val future=CompletableFuture<Any?>();calls.incrementAndGet()
                peak.accumulateAndGet(active.incrementAndGet(),::maxOf)
                entered.offer(future);PendingAction(future){future.cancel(false)}
            })
        }).use { engine ->
            engine.run(RuleDefinition(hook=null,actions=listOf(scope(List(9){ScriptNode(provider="test.limit")}))),
                retirementLease=AutoCloseable {retired.countDown()})
            val first=List(4){requireNotNull(entered.poll(5,TimeUnit.SECONDS))}
            assertEquals(4,calls.get())
            first.forEach(::finish)
            repeat(5){finish(requireNotNull(entered.poll(5,TimeUnit.SECONDS)))}
            assertEquals(RunStatus.SUCCESS,done.poll(5,TimeUnit.SECONDS)?.status)
            assertTrue(retired.await(5,TimeUnit.SECONDS));assertEquals(9,calls.get())
            assertEquals("pending leaves must retain their permit until completion",4,peak.get())
            assertEquals(0,active.get())
        }
    }
    @Test fun contiguousScriptBatchesPreserveAffinityNativeBoundariesAndContinuePolicy() {
        LocalRuntimeHost(null,ShellExecutor()).use { base ->
            val batches=java.util.Collections.synchronizedList(ArrayList<ScriptThread>())
            val leaves=java.util.Collections.synchronizedList(ArrayList<ScriptThread>())
            val host=object:RuntimeHost by base {
                override suspend fun <T> scriptSequence(thread:ScriptThread,block:suspend ()->T):T {
                    batches.add(thread);return base.scriptSequence(thread,block)
                }
                override suspend fun onThreadSuspending(thread:ScriptThread,token:RunToken,block:()->Any?):Any? =
                    base.onThreadSuspending(thread,token) { leaves.add(thread);block() }
            }
            val nodes=listOf(
                action("a"),action("b"),ScriptNode(provider="test.boundary"),
                action("io1").copy(thread=ScriptThread.IO),action("io2").copy(thread=ScriptThread.IO),
                action("ui1").copy(thread=ScriptThread.UI),
                ScriptNode(language=Language.MVEL,source="throw new RuntimeException('continue')",thread=ScriptThread.UI,continueOnError=true),
                action("ui2").copy(thread=ScriptThread.UI))
            val done=LinkedBlockingQueue<ExecutionRecord>();val retired=CountDownLatch(1)
            RuleEngine("sequence-affinity",host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)},configureHandlers={h ->
                h.registerTest("test.boundary",ActionHandler { _,_,_ ->
                    assertEquals(listOf(ScriptThread.Default,ScriptThread.Default),leaves.toList());true
                })
            }).use {engine ->
                val rule=RuleDefinition(hook=null,actions=listOf(scope(nodes,FlowExecution.SEQUENTIAL)))
                engine.prepareRule(rule);engine.run(rule,retirementLease=AutoCloseable {retired.countDown()})
                val result=requireNotNull(done.poll(10,TimeUnit.SECONDS))
                assertTrue(retired.await(5,TimeUnit.SECONDS))
                assertEquals(RunStatus.FAILED,result.status)
                assertEquals(listOf(ScriptThread.Default,ScriptThread.IO,ScriptThread.UI),batches.toList())
                assertEquals(nodes.filter {it.provider.isEmpty()}.map {it.thread},leaves.toList())
                assertEquals("ui2",result.steps.first {it.nodeId==nodes.last().id}.output["value"])
            }
        }
    }
    @Test fun scriptConditionBatchShortCircuitsBeforeLaterEffects() {
        LocalRuntimeHost(null,ShellExecutor()).use {base ->
            val called=AtomicInteger();val batches=AtomicInteger()
            val host=object:RuntimeHost by base {
                override suspend fun <T> scriptSequence(thread:ScriptThread,block:suspend ()->T):T {
                    batches.incrementAndGet();return base.scriptSequence(thread,block)
                }
                override suspend fun onThreadSuspending(thread:ScriptThread,token:RunToken,block:()->Any?):Any? =
                    base.onThreadSuspending(thread,token) {called.incrementAndGet();block()}
            }
            val done=LinkedBlockingQueue<ExecutionRecord>();val retired=CountDownLatch(1)
            RuleEngine("sequence-short-circuit",host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)}).use {engine ->
                val rule=RuleDefinition(hook=null,conditions=listOf(ScriptNode(language=Language.MVEL,source="false"),
                    ScriptNode(language=Language.MVEL,source="throw new RuntimeException('must not run')")),actions=listOf(action("never")))
                engine.prepareRule(rule);engine.run(rule,retirementLease=AutoCloseable {retired.countDown()})
                assertEquals(RunStatus.NOT_MATCHED,requireNotNull(done.poll(10,TimeUnit.SECONDS)).status)
                assertTrue(retired.await(5,TimeUnit.SECONDS));assertEquals(1,called.get());assertEquals(1,batches.get())
            }
        }
    }

}
