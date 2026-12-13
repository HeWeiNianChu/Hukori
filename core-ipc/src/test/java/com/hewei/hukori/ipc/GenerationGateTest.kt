package com.hewei.hukori.ipc

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class GenerationGateTest {
    @Test fun anInFlightCallPreventsRetirementAndCanResume() {
        val gate=GenerationGate()
        assertTrue(gate.enter());assertTrue(gate.pause());assertFalse(gate.enter())
        assertEquals(1L,gate.active);gate.leave();assertEquals(0L,gate.active)
        gate.resume();assertTrue(gate.enter());gate.leave()
    }
    @Test fun exceptionsAlwaysReleaseTheirLease() {
        val gate=GenerationGate()
        try{gate.withLease{throw IllegalArgumentException("fixture")}}catch(_:IllegalArgumentException){}
        assertEquals(0L,gate.active);assertTrue(gate.pause())
    }
    @Test fun concurrentAdmissionsAndTwentyGenerationsDoNotLeak() {
        val pool=Executors.newFixedThreadPool(4)
        try {
            repeat(20){
                val gate=GenerationGate();val start=CountDownLatch(1);val entered=AtomicInteger()
                val tasks=(1..4).map{pool.submit {start.await();repeat(2000){if(gate.enter()){entered.incrementAndGet();gate.leave()}}}}
                start.countDown();gate.pause();tasks.forEach{it.get(3,TimeUnit.SECONDS)}
                assertFalse(gate.accepting);assertEquals(0L,gate.active);assertFalse(gate.enter())
                gate.resume();gate.withLease{assertEquals(1L,gate.active)};assertEquals(0L,gate.active)
            }
        }finally{pool.shutdownNow();assertTrue(pool.awaitTermination(2,TimeUnit.SECONDS))}
    }
}
