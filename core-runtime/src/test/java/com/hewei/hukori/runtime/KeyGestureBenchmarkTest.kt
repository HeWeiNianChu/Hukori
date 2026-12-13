package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import java.io.File
import java.lang.management.ManagementFactory
import org.junit.Test

/** Opt-in host measurements: no Binder, framework Hook or battery claim. */
class KeyGestureBenchmarkTest {
    @Test fun callbacksAndIdleMouse(){
        if(System.getenv("HUKORI_KEY_BENCHMARK")!="true")return
        val bean=ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val thread=Thread.currentThread().threadId()
        val report=StringBuilder("Host JVM; production recognizer; no framework/input source overhead\n")
        for(count in listOf(1,10,100))for(kind in listOf("indexed","overlapping"))for(round in 1..3){
            val machine=KeyGestureMachine{true}
            val config=KeyTriggers.defaults(KeyTriggers.SINGLE)
            machine.configure((0 until count).map{i->
                val c=if(kind=="indexed")config.copy(steps=listOf(KeyChord(members=listOf(KeyMember(button=KeyButton(code=25+i))))))
                    else config.copy(gesture=KeyGesture.DOUBLE,doubleMs=100+i.toLong())
                KeyGestureMachine.Subscription("r$i","t$i",KeyTriggers.SINGLE,c)
            })
            var time=1L;var id=1L
            repeat(3000){machine.feed(KeyGestureMachine.Input(25,true,time,id));machine.feed(KeyGestureMachine.Input(25,false,time+10,id));machine.deadline(time+300);time+=1000;id++}
            val times=LongArray(4000);val allocated=bean.getThreadAllocatedBytes(thread);val cpu=bean.currentThreadCpuTime
            for(i in times.indices){
                val input=KeyGestureMachine.Input(25,i%2==0,time,id)
                val before=System.nanoTime();machine.feed(input);times[i]=System.nanoTime()-before
                time+=10;if(i%2==1)id++
            }
            val cpuPer=(bean.currentThreadCpuTime-cpu)/times.size
            val bytesPer=(bean.getThreadAllocatedBytes(thread)-allocated)/times.size
            times.sort()
            report.append("$count/$kind/$round n=${times.size} p50=${times[2000]} p95=${times[3800]} p99=${times[3960]} ns cpu=$cpuPer ns allocated=$bytesPer B overflows=${machine.overflows}\n")
        }
        val mouse=KeyMouseButtons(8f);var next=0L;val nextStroke:()->Long={++next}
        mouse.update(1,0,1,0f,0f,nextStroke=nextStroke)
        val allocated=bean.getThreadAllocatedBytes(thread);val cpu=bean.currentThreadCpuTime
        repeat(100_000){mouse.update(1,0,1,0f,0f,nextStroke=nextStroke)}
        report.append("mouse unchanged-held n=100000 cpu=${(bean.currentThreadCpuTime-cpu)/100000} ns allocated=${(bean.getThreadAllocatedBytes(thread)-allocated)/100000} B\n")
        File("build/reports/key-gesture-benchmark.txt").apply{parentFile.mkdirs();writeText(report.toString())}
        println(report)
    }
}
