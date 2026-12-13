package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class ScreenCaptureCancellationTest {
    @Test fun pendingInterestRegistrationDoesNotBlockDiagnosticsOrPublishUnreadyEvents() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val pending=LinkedBlockingQueue<()->Unit>()
        val tasks=object:ScreenTaskQueue {
            override fun post(delayMs:Long,task:()->Unit):AutoCloseable { pending.add(task);return AutoCloseable { pending.remove(task) } }
            override fun close() { pending.clear() }
        }
        val port=object:ScreenContentPort {
            override fun setInterests(queries:List<ScreenQuery>,changed:(ScreenChange)->Unit) {
                if(queries.isNotEmpty()) {
                    changed(ScreenChange(0));entered.countDown();check(release.await(3,TimeUnit.SECONDS));error("registration failed")
                }
            }
            override fun capture(query:ScreenQuery,token:RunToken):ScreenSnapshot=error("unready capture")
            override fun close() { }
        }
        val engine=ScreenContentEngine(port,tasks);val worker=Executors.newSingleThreadExecutor()
        try {
            val subscribing=worker.submit {
                assertThrows(IllegalStateException::class.java) { engine.subscribe("pending",ScreenWatchSpec(ScreenQuery())) { error("unready hit") } }
            }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            assertEquals(0L,engine.counters().getValue("pendingReads"));assertFalse(engine.isIdle());assertTrue(pending.isEmpty())
            release.countDown();subscribing.get(2,TimeUnit.SECONDS);assertTrue(engine.isIdle())
        } finally { release.countDown();worker.shutdownNow();engine.close() }
    }
    @Test fun queuedCaptureCancellationDoesNotWaitForOrReleaseTheActiveCapture() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val captures=AtomicInteger();val closed=AtomicInteger()
        val port=object:ScreenContentPort {
            override fun setInterests(queries:List<ScreenQuery>,changed:(ScreenChange)->Unit) { }
            override fun capture(query:ScreenQuery,token:RunToken):ScreenSnapshot {
                captures.incrementAndGet();entered.countDown();check(release.await(3,TimeUnit.SECONDS))
                return ScreenSnapshot(capturedAt=0,capturedNanos=0,durationNanos=0,userId=0,displayId=0,generation=0,windows=emptyList(),nodes=emptyList())
            }
            override fun close() { closed.incrementAndGet() }
        }
        val engine=ScreenContentEngine(port);val workers=Executors.newFixedThreadPool(2)
        try {
            val active=workers.submit { engine.read(ScreenQuery(),RunToken()) }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            val token=RunToken()
            val queued=workers.submit {
                assertThrows(CancellationException::class.java) { engine.read(ScreenQuery(),token) }
            }
            token.cancelled=true;queued.get(1,TimeUnit.SECONDS)
            assertEquals(1,captures.get());assertEquals(0,closed.get());assertFalse(engine.isIdle())
            release.countDown();active.get(2,TimeUnit.SECONDS);assertTrue(engine.isIdle())
        } finally { release.countDown();workers.shutdownNow();engine.close() }
        assertEquals(1,closed.get())
    }
}
