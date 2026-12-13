package com.hewei.hukori.data

import org.junit.Assert.*
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

class StartupStepsTest {
    private class Queue : Executor {
        val tasks=ArrayDeque<Runnable>()
        override fun execute(command:Runnable) { tasks.addLast(command) }
        fun drain() { var budget=100;while(tasks.isNotEmpty()){check(--budget>0);tasks.removeFirst().run()} }
    }
    @Test fun unlockAndFailureAreIndependentAndOnlyRealEventsRetry() {
        val queue=Queue();var unlocked=false;var attempts=0;var storage=0;var sibling=0
        val steps=StartupSteps(queue,{unlocked},{true},{},listOf(
            StartupSteps.Step("listener"){attempts++;check(attempts>1);true},
            StartupSteps.Step("tokens",true){storage++;true},
            StartupSteps.Step("shell"){sibling++;true},
        ))
        steps.request();queue.drain()
        assertEquals(1,attempts);assertEquals(0,storage);assertEquals(1,sibling)
        assertEquals(StartupState.WAITING_UNLOCK,steps.snapshot().getValue("tokens").state)
        assertEquals(StartupState.FAILED,steps.snapshot().getValue("listener").state)
        assertTrue(queue.tasks.isEmpty())
        unlocked=true;steps.request();queue.drain()
        repeat(100){steps.request()};queue.drain()
        assertEquals(2,attempts);assertEquals(1,storage);assertEquals(1,sibling)
        assertTrue(steps.snapshot().values.all{it.state==StartupState.COMPLETE})
    }
    @Test fun eventDuringFailureKeepsOneTailDemandAndSuccessIsNotRepeated() {
        val queue=Queue();var calls=0;lateinit var steps:StartupSteps
        steps=StartupSteps(queue,{true},{true},{},listOf(StartupSteps.Step("attach"){
            calls++;if(calls==1){repeat(100){steps.request()};error("owned failure")};true
        }))
        steps.request();queue.drain()
        assertEquals(2,calls);assertTrue(queue.tasks.isEmpty())
    }
    @Test fun dependenciesWaitForSuccessfulCompletionAndCanBeInvalidatedDuringWork() {
        val queue=Queue();var attached=0;var listener=0;lateinit var steps:StartupSteps
        steps=StartupSteps(queue,{true},{true},{},listOf(
            StartupSteps.Step("host"){true},
            StartupSteps.Step("attach",after=setOf("host")){attached++;if(attached==1)steps.request(setOf("attach"));true},
            StartupSteps.Step("listener"){listener++;true},
        ))
        steps.request();assertEquals(2,queue.tasks.size);queue.drain()
        assertEquals(2,attached);assertEquals(1,listener)
    }
    @Test fun retirementWaitsForRealReturnAndRejectsOldCompletion() {
        val queue=Queue();var current=true;lateinit var steps:StartupSteps
        steps=StartupSteps(queue,{true},{current},{},listOf(StartupSteps.Step("read"){
            current=false;assertFalse(steps.close().isDone);true
        }))
        steps.request();queue.drain()
        assertTrue(steps.close().isDone)
        assertNotEquals(StartupState.COMPLETE,steps.snapshot().getValue("read").state)
        steps.request();assertTrue(queue.tasks.isEmpty())
    }
    @Test fun rejectedAdmissionIsRecoverableAndDoesNotSpin() {
        var reject=true;var ran=0
        val executor=Executor { if(reject)throw RejectedExecutionException() else it.run() }
        val steps=StartupSteps(executor,{true},{true},{},listOf(StartupSteps.Step("read"){ran++;true}))
        steps.request();assertEquals(StartupState.FAILED,steps.snapshot().getValue("read").state)
        reject=false;steps.request();assertEquals(1,ran)
    }
}
