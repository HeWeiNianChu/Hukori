package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.*

/** Opt-in host benchmark. Timed completion and actual resource retirement are distinct. */
class ExecutionDomainBenchmarkTest {
    @Test fun schedulingBaseline() = measure(warm=false,explicit=false)
    @Test fun warmedFlowScheduling() = measure(warm=true,explicit=false)
    @Test fun warmedDomainScheduling() {
        if(System.getenv("HUKORI_DOMAIN_EXPLICIT")=="1")measure(warm=true,explicit=true)
    }
    private fun measure(warm:Boolean,explicit:Boolean) {
        if (System.getenv("HUKORI_DOMAIN_BENCHMARK") != "1") return
        val warmups=System.getenv("HUKORI_DOMAIN_WARMUPS")?.toInt() ?: 5
        val sampleCount=System.getenv("HUKORI_DOMAIN_SAMPLES")?.toInt() ?: 20
        require(warmups>=0 && sampleCount>=20)
        val workloads=System.getenv("HUKORI_DOMAIN_WORKLOADS")?.split(",") ?: listOf("wait","script","mixed","nested")
        val sizes=System.getenv("HUKORI_DOMAIN_SIZES")?.split(",")?.map(String::toInt) ?: listOf(1,4,16,64)
        val modes=System.getenv("HUKORI_DOMAIN_MODES")?.split(",")?.map(FlowExecution::valueOf) ?: FlowExecution.entries
        fun List<Long>.quantile(q:Double)=this[(if(q==.5)size/2 else kotlin.math.ceil(size*q).toInt()-1).coerceIn(indices)]
        val scheduler=ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy=true }
        val done=LinkedBlockingQueue<ExecutionRecord>()
        val os=ManagementFactory.getOperatingSystemMXBean() as com.sun.management.OperatingSystemMXBean
        val threads=ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        threads.isThreadAllocatedMemoryEnabled=true
        fun allocations()=threads.allThreadIds.associateWith {threads.getThreadAllocatedBytes(it).coerceAtLeast(0)}
        val gc=ManagementFactory.getGarbageCollectorMXBeans()
        val raw=ArrayList<String>()
        val engineBegan=System.nanoTime()
        LocalRuntimeHost(null,ShellExecutor()).use {host->
        RuleEngine("domain-benchmark",host=host,changed={if(it.status!=RunStatus.RUNNING)done.offer(it)},configureHandlers={h->
            h.register("bench.wait",ActionHandler{_,_,_->
                val f=CompletableFuture<Any?>();val timer=scheduler.schedule({f.complete(true)},2,TimeUnit.MILLISECONDS)
                PendingAction(f){timer.cancel(false)}
            },ConditionHandler{it==true})
        }).use {engine->
            println("DOMAIN_ENGINE warm=$warm explicit=$explicit initialization_ns=${System.nanoTime()-engineBegan}")
            for(workload in workloads) for(size in sizes) for(mode in modes) {
                fun block(actions:List<ScriptNode>,execution:FlowExecution)=if(explicit) ScriptNode(provider="flow.action_scope",
                    configuration=mapOf("spec" to Wire.json.parseToJsonElement("""{"execution":"$execution","actions":${Wire.json.encodeToString(kotlinx.serialization.builtins.ListSerializer(ScriptNode.serializer()),actions)}}""")))
                    else ScriptNode(provider=FlowCapabilities.IF,
                    configuration=FlowCapabilities.config(FlowSpec(branches=listOf(FlowBranch(
                        condition=FlowCondition(node=ScriptNode(language=Language.MVEL,source="true")),block=FlowBlock(actions,execution))))))
                val leaves=List(size){ index ->
                    if(workload=="script" || workload=="mixed" && index%2==0) ScriptNode(language=Language.MVEL,source="total=0; for(i=0;i<500;i++){total+=i;} total")
                    else ScriptNode(provider="bench.wait")
                }
                val nodes=if(workload=="nested")leaves.chunked(4).map{block(it,FlowExecution.PARALLEL)}else leaves
                val rule=RuleDefinition(hook=null,actions=listOf(block(nodes,mode)))
                // Keep the program owner alive across runs only in the warm variant.
                // Cold baseline remains unchanged, including per-run prepare/forget.
                val anchor=rule.copy(id=java.util.UUID.randomUUID().toString())
                if(warm)engine.prepareRule(anchor)
                val samples=ArrayList<Long>();val cpu=ArrayList<Long>();val allocated=ArrayList<Long>();val leafWork=ArrayList<Long>()
                val leafIds=leaves.map {it.id}.toSet()
                val scriptIds=leaves.filter {it.provider.isEmpty()}.map {it.id}.toSet()
                val preparations=ArrayList<Long>();val totals=ArrayList<Long>();val queues=ArrayList<Long>()
                val beforeGc=gc.sumOf {it.collectionCount}
                repeat(warmups+sampleCount){round->
                    val sample=rule.copy(id=java.util.UUID.randomUUID().toString())
                    val prepareBegan=System.nanoTime();engine.prepareRule(sample);val preparation=System.nanoTime()-prepareBegan
                    val retired=CountDownLatch(1);val beforeAllocation=allocations();val beforeCpu=os.processCpuTime
                    val start=System.nanoTime();engine.run(sample,retirementLease=AutoCloseable{retired.countDown()})
                    val result=requireNotNull(done.poll(10,TimeUnit.SECONDS));val elapsed=System.nanoTime()-start
                    assertEquals(result.error,RunStatus.SUCCESS,result.status)
                    assertTrue("run did not retire",retired.await(10,TimeUnit.SECONDS))
                    val retirementNs=System.nanoTime()-start
                    assertEquals("Missing or duplicated leaf",size,result.steps.count {it.nodeId in leafIds})
                    assertTrue("Script result mismatch",result.steps.filter {it.nodeId in scriptIds}.all {it.output["mvelRet"]=="124750"})
                    val usedCpu=os.processCpuTime-beforeCpu
                    val usedBytes=allocations().entries.sumOf{(id,value)->(value-(beforeAllocation[id] ?: 0)).coerceAtLeast(0)}
                    if(round>=warmups){preparations+=preparation;totals+=preparation+elapsed;queues+=result.queueDurationNs ?: 0L;samples+=elapsed;cpu+=usedCpu;allocated+=usedBytes;leafWork+=result.steps.filter {it.nodeId in leafIds}.sumOf {it.executionDurationNs ?: 0L};raw+="$workload,$size,$mode,$round,$elapsed,$usedCpu,$usedBytes,$preparation,${preparation+elapsed},${result.queueDurationNs ?: 0L},$retirementNs"}
                    engine.forgetRule(sample.id)
                }
                if(warm)engine.forgetRule(anchor.id)
                samples.sort();cpu.sort();allocated.sort();leafWork.sort();preparations.sort();totals.sort();queues.sort()
                println("${if(warm)if(explicit)"DOMAIN_SCOPE_WARM" else "DOMAIN_WARM" else "DOMAIN_BENCH"} workload=$workload size=$size mode=$mode n=${samples.size} p50_ns=${samples.quantile(.5)} p95_ns=${samples.quantile(.95)} p99_ns=${samples.quantile(.99)} cpu_p50_ns=${cpu.quantile(.5)} alloc_p50_bytes=${allocated.quantile(.5)} leaf_work_p50_ns=${leafWork.quantile(.5)} prepare_p50_ns=${preparations.quantile(.5)} prepare_p95_ns=${preparations.quantile(.95)} prepare_run_p50_ns=${totals.quantile(.5)} prepare_run_p95_ns=${totals.quantile(.95)} queue_p50_ns=${queues.quantile(.5)} queue_p95_ns=${queues.quantile(.95)} gc=${gc.sumOf{it.collectionCount}-beforeGc}")
            }
            engine.close();assertTrue("Engine did not fully close",engine.awaitClosed(5000))
        }
        }
        raw.forEach {println("${if(warm)if(explicit)"DOMAIN_SCOPE_WARM_RAW" else "DOMAIN_WARM_RAW" else "DOMAIN_RAW"} $it")}
        scheduler.shutdownNow();assertTrue(scheduler.awaitTermination(5,TimeUnit.SECONDS))
    }
}
