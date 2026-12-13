package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test
import java.lang.management.ManagementFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Host-only latency/allocation evidence, not an ART hook or physical sensor benchmark. */
class PrivacyPerformanceTest {
    @Test fun hostCaptureAndDeliveryPreserveEveryEdge() {
        val key=PrivacyObservations.Key(10001,"test.app",27,"default:0",null)
        val model=PrivacyObservations(36);val transactions=PrivacyTransactions();val receiver=Any()
        repeat(20000) {val a=PrivacyObservations.Snapshot(key,false);val t=transactions.enter(receiver){a};check(transactions.leave(t));model.update(a.copy(active=true));model.update(a)}
        val timings=LongArray(10000)
        val bean=ManagementFactory.getThreadMXBean() as? com.sun.management.ThreadMXBean
        val tid=Thread.currentThread().id
        val allocated=bean?.takeIf{it.isThreadAllocatedMemorySupported}?.getThreadAllocatedBytes(tid)
        repeat(timings.size) {i->
            val before=System.nanoTime();val s=PrivacyObservations.Snapshot(key,false);val t=transactions.enter(receiver){s};check(transactions.leave(t))
            check(model.update(s.copy(active=true))!!.started);check(!model.update(s)!!.started)
            timings[i]=System.nanoTime()-before
        }
        val bytes=allocated?.let{bean!!.getThreadAllocatedBytes(tid)-it}
        timings.sort()
        val delays=LongArray(2000);var index=0;var sent=0L;var latch=CountDownLatch(1)
        val stream=PrivacyStream(36,{1},{0},{edge,nanos,_->check(edge.started==(index%2==0));delays[index++]=System.nanoTime()-nanos;latch.countDown()},{})
        try {
            val token=stream.beginBaseline();stream.seed(token,emptyList())
            repeat(delays.size) {i->latch=CountDownLatch(1);sent=System.nanoTime();stream.accept(token,PrivacyObservations.Snapshot(key,i%2==0),sent);assertTrue(latch.await(3,TimeUnit.SECONDS))}
            assertEquals(delays.size,index);assertEquals(0,stream.stats.overflow.get());assertEquals(0,stream.stats.failed.get())
        } finally {stream.close()}
        delays.sort()
        fun pct(v:LongArray)=listOf(50,95,99).joinToString {p->"p$p=${v[(v.lastIndex*p)/100]}ns"}
        println("HUKORI_PRIVACY_HOST capture_pair ${pct(timings)} allocated_bytes_per_pair=${bytes?.div(timings.size)}")
        println("HUKORI_PRIVACY_HOST single_outstanding_delivery ${pct(delays)} edges=$index")
    }
}
