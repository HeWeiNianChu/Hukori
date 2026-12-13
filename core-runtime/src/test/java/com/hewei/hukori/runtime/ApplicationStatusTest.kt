package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class ApplicationStatusTest {
    @Test fun engineSharesOneDecisionSnapshotAndInvalidatesItAfterActions() {
        val samples=AtomicInteger();var running=true
        val binding=object:SystemControlBinding {
            override fun execute(plan:SystemControlPlan,token:RunToken):Any {running=false;return "ACCEPTED"}
            override fun read(plan:SystemControlPlan,token:RunToken):Any = token.applicationSamples.getOrPut(this) {
                samples.incrementAndGet();ApplicationProcessSnapshot(if(running)listOf(ApplicationProcess("com.a",0,10,setOf("com.a")))else emptyList())
            }
            override fun matches(plan:SystemControlPlan,value:Any)=ApplicationMatching.match(plan) {(value as ApplicationProcessSnapshot).running(0,it)}
        }
        val controller=SystemControlController(SystemControlBackend { _,_->binding },{0})
        LocalRuntimeHost(null,ShellExecutor()).use {host->
            val done=LinkedBlockingQueue<ExecutionRecord>();val retired=CountDownLatch(1)
            RuleEngine("application-samples",host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)},configureHandlers={SystemControlRuntime.register(it,host,controller)}).use {engine->
                fun check(state:String)=ScriptNode(provider=ApplicationCapabilities.RUNNING,configuration=mapOf("packageName" to JsonPrimitive("com.a"),"state" to JsonPrimitive(state)))
                val domain=ScriptNode(provider=ExecutionDomains.CONDITION,configuration=ExecutionDomains.config(ExecutionDomainSpec(
                    condition=FlowCondition(children=List(8) {FlowCondition(node=check("ON"))}))))
                val marker=ScriptNode(language=Language.MVEL,source="'fresh'",outputKey="fresh")
                val branch=ScriptNode(provider=FlowCapabilities.IF,configuration=FlowCapabilities.config(FlowSpec(branches=listOf(
                    FlowBranch(condition=FlowCondition(node=check("OFF")),block=FlowBlock(listOf(marker)))))))
                val rule=RuleDefinition(hook=null,conditions=listOf(domain),actions=listOf(
                    ScriptNode(provider=ApplicationCapabilities.START_PROCESS,configuration=mapOf("packageName" to JsonPrimitive("com.a"))),branch))
                engine.prepareRule(rule);engine.run(rule,retirementLease=AutoCloseable {retired.countDown()})
                val result=requireNotNull(done.poll(5,TimeUnit.SECONDS))
                assertEquals(result.error,RunStatus.SUCCESS,result.status)
                assertEquals("fresh",result.steps.first {it.nodeId==marker.id}.output["fresh"])
                assertEquals(2,samples.get());assertTrue(retired.await(5,TimeUnit.SECONDS))
                engine.close();assertTrue(engine.awaitClosed(5000))
            }
        }
        controller.close();assertTrue(controller.awaitClosed(5000))
    }
    @Test fun processMembershipBudgetIncludesEveryIndexedIdentity() {
        val memberships=(0 until 256).map {"com.example."+"x".repeat(480)+it}.toSet()
        assertThrows(IllegalArgumentException::class.java) {
            ApplicationProcessSnapshot(List(64){ApplicationProcess("com.example:worker",0,it+1,memberships)})
        }
        assertThrows(IllegalArgumentException::class.java) {
            ApplicationVisibilitySnapshot(listOf(ApplicationVisibility("x".repeat(513),0,0)))
        }
    }
    @Test fun processesMatchMembershipUserAndExactNameIncludingSecondaryAndCachedRows() {
        val source=ApplicationProcessSnapshot(listOf(
            ApplicationProcess("com.a:worker",0,101,setOf("com.a")),
            ApplicationProcess("shared",0,102,setOf("com.b","com.c")),
            ApplicationProcess("com.a",10,103,setOf("com.a")),
            ApplicationProcess("com.dead",0,0,setOf("com.dead"))))
        assertTrue(source.running(0,"com.a"));assertFalse(source.running(0,"com.a","com.a"))
        assertTrue(source.running(0,"com.a","com.a:worker"));assertTrue(source.running(10,"com.a","com.a"))
        assertFalse(source.running(1,"com.a"));assertFalse(source.running(0,"com.dead"))
        assertTrue(source.running(0,"com.b","shared"));assertFalse(source.running(0,"com.d","shared"))
    }
    @Test fun visibilityIncludesEveryVisibleActivityAndRespectsDisplays() {
        val source=ApplicationVisibilitySnapshot(listOf(ApplicationVisibility("com.a",0,0),ApplicationVisibility("com.b",0,0),ApplicationVisibility("com.c",0,2)))
        assertTrue(source.visible(0,"com.a",false));assertTrue(source.visible(0,"com.b",false))
        assertFalse(source.visible(0,"com.c",false));assertTrue(source.visible(0,"com.c",true));assertFalse(source.visible(10,"com.a",true))
    }
    @Test fun allAbsentIsPerTargetAndReadFailuresAreNotBooleanResults() {
        val plan=SystemControlPlan(ApplicationCapabilities.RUNNING,"test",mapOf("packageName" to "com.a\ncom.b","state" to "OFF","combination" to "ALL"))
        assertFalse(ApplicationMatching.match(plan){it=="com.a"})
        assertTrue(ApplicationMatching.match(plan){false})
        assertThrows(CapabilityUnavailable::class.java) { ApplicationMatching.match(plan){throw CapabilityUnavailable("unreadable")} }
    }
}
