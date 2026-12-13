package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class DialogQueueOwnershipTest {
    @Test fun teardownDuringCreationClosesLateHandleAndDeliversOnce() {
        for(close in listOf(false,true)) {
            val entered=CountDownLatch(1);val release=CountDownLatch(1)
            val handles=AtomicInteger();val callbacks=AtomicInteger()
            val queue=DialogQueue({_,_,done ->
                entered.countDown();check(release.await(3,TimeUnit.SECONDS))
                done(Result.success(DialogReply("confirmed"))) // stale result after host teardown
                AutoCloseable { handles.incrementAndGet() }
            })
            val worker=Executors.newSingleThreadExecutor()
            try {
                val task=worker.submit { queue.submit(DialogSpec()) { callbacks.incrementAndGet() } }
                assertTrue(entered.await(2,TimeUnit.SECONDS))
                if(close) queue.close() else queue.failAll(CapabilityUnavailable("用户已切换"))
                assertEquals(1,callbacks.get())
                assertEquals(1,queue.size()) // creation still owns potential resources
                release.countDown();task.get(2,TimeUnit.SECONDS)
                assertEquals(1,handles.get());assertEquals(1,callbacks.get());assertEquals(0,queue.size())
                queue.close();assertEquals(1,handles.get())
            } finally { release.countDown();worker.shutdownNow();queue.close() }
        }
    }
    @Test fun synchronousCompletionDisposesHandleOnce() {
        val closed=AtomicInteger();val replies=AtomicInteger()
        val queue=DialogQueue({_,_,done ->
            done(Result.success(DialogReply("confirmed")))
            done(Result.success(DialogReply("back")))
            AutoCloseable { closed.incrementAndGet() }
        })
        val request=queue.submit(DialogSpec()) { replies.incrementAndGet() }
        request.close();request.close();queue.close()
        assertEquals(1,closed.get());assertEquals(1,replies.get());assertEquals(0,queue.size())
    }
    @Test fun duplicateCancellationWaitsForAcknowledgementWithoutClosingTwice() {
        lateinit var complete:(Result<DialogReply>)->Unit
        val closed=AtomicInteger();val replies=AtomicInteger()
        val queue=DialogQueue({_,_,done -> complete=done;AutoCloseable { closed.incrementAndGet() } })
        val request=queue.submit(DialogSpec()) { replies.incrementAndGet() }
        request.close();request.close()
        assertEquals(1,queue.size());assertEquals(1,closed.get())
        complete(Result.success(DialogReply("back")));queue.close()
        assertEquals(0,queue.size());assertEquals(1,closed.get());assertEquals(0,replies.get())
    }
    @Test fun cleanupFailureRetainsOwnershipAndDoesNotSkipOtherCallbacks() {
        val error=IllegalStateException("close failed");val callbacks=AtomicInteger()
        val queue=DialogQueue({_,_,_ -> AutoCloseable { throw error } })
        queue.submit(DialogSpec()) { callbacks.incrementAndGet() }
        queue.submit(DialogSpec()) { callbacks.incrementAndGet() }
        queue.close()
        assertEquals(2,callbacks.get());assertEquals(listOf(error),queue.cleanupFailures().values.toList())
        assertEquals(1,queue.size())
    }
    @Test fun explicitRecoveryRetiresFailedHandleWithoutRetryingSuccessfulOnes() {
        var fail=true;val calls=AtomicInteger()
        val queue=DialogQueue({_,_,done -> AutoCloseable { calls.incrementAndGet();check(!fail);done(Result.success(DialogReply("cancelled"))) } })
        queue.submit(DialogSpec()) {};queue.close()
        assertEquals(1,queue.size());assertEquals(1,calls.get())
        fail=false;queue.retryCleanup();queue.retryCleanup()
        assertEquals(0,queue.size());assertEquals(2,calls.get());assertTrue(queue.cleanupFailures().isEmpty())
    }
    @Test fun cleanupDoesNotHoldQueueMonitor() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val queue=DialogQueue({_,_,_ -> AutoCloseable { entered.countDown();check(release.await(3,TimeUnit.SECONDS)) } })
        queue.submit(DialogSpec()) {}
        val worker=Executors.newSingleThreadExecutor()
        try {
            val closing=worker.submit { queue.close() }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            // Acquires the monitor while cleanup remains blocked.
            assertTrue(queue.cleanupFailures().isEmpty())
            release.countDown();closing.get(2,TimeUnit.SECONDS)
        } finally { release.countDown();worker.shutdownNow() }
    }
    @Test fun presentationFailureReportsOnceAndKeepsTheNextWindowQueued() {
        val started=ArrayList<String>()
        val completions=ArrayList<(Result<DialogReply>)->Unit>()
        val replies=ArrayList<Result<DialogReply>>()
        val queue=DialogQueue({id,_,done -> started+=id;completions+=done;AutoCloseable {} })
        queue.submit(DialogSpec()) { replies+=it }
        queue.submit(DialogSpec()) { replies+=it }
        queue.presentationFailed(started.single(),IllegalStateException("window removal failed"))
        queue.presentationFailed(started.single(),IllegalStateException("duplicate"))
        assertEquals(1,replies.size);assertTrue(replies.single().isFailure)
        assertEquals(1,started.size);assertEquals(2,queue.size())
        completions.first()(Result.success(DialogReply("cancelled")))
        assertEquals(2,started.size);assertEquals(1,replies.size)
        completions.last()(Result.success(DialogReply("confirmed")))
        assertEquals(2,replies.size);assertEquals("confirmed",replies.last().getOrThrow().status)
        assertEquals(0,queue.size());queue.close()
    }
    @Test fun userResetWaitsForPhysicalRetirementBeforeAcceptingTheNextWindow() {
        val completions=ArrayList<(Result<DialogReply>)->Unit>()
        val replies=ArrayList<Result<DialogReply>>()
        val closes=AtomicInteger()
        val queue=DialogQueue({_,_,done -> completions+=done;AutoCloseable { closes.incrementAndGet() } })
        queue.submit(DialogSpec()) { replies+=it }
        queue.failAll(CapabilityUnavailable("用户已切换"))
        queue.submit(DialogSpec()) { replies+=it }
        assertEquals(1,closes.get());assertEquals(1,replies.size)
        assertEquals(1,completions.size);assertEquals(2,queue.size())
        completions.first()(Result.success(DialogReply("back")))
        assertEquals(2,completions.size);assertEquals(1,replies.size)
        completions.last()(Result.success(DialogReply("confirmed")))
        assertEquals(2,replies.size);assertEquals(0,queue.size());queue.close()
    }
}
