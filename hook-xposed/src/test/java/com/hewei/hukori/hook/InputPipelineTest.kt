package com.hewei.hukori.hook

import com.hewei.hukori.ipc.HookPeerIdentity
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.RunToken
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class InputPipelineTest {
    private class Peer(val respond:(String,InputPeerCallback)->Unit):InputPeerEndpoint {
        override var alive=true
        val calls=AtomicInteger();val cancels=CountDownLatch(1)
        override fun execute(id:String,payload:String,callback:InputPeerCallback) { calls.incrementAndGet();respond(payload,callback) }
        override fun cancel(id:String) { cancels.countDown() }
    }
    private fun until()=System.nanoTime()+TimeUnit.SECONDS.toNanos(4)
    @Test fun blockedSenderCannotOccupyEveryWorkerOrRetireBeforeItExits()=runBlocking {
        val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val callbacks=CompletableDeferred<InputPeerCallback>()
        val slow=Peer { _,cb -> callbacks.complete(cb);entered.countDown();check(release.await(5,TimeUnit.SECONDS)) }
        val fast=Peer { _,cb -> cb.complete("ok");cb.retired() }
        val requests=InputPeerRequests();val scope=InputRequestScope();val other=InputRequestScope()
        try {
            val pending=async(Dispatchers.Default) { requests.execute(slow,scope,"first",until()) }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            assertEquals("ok",withTimeout(2000) { requests.execute(fast,other,"second",until()) })
            pending.cancelAndJoin();assertTrue(slow.cancels.await(2,TimeUnit.SECONDS))
            val retired=async { scope.awaitRetired() }
            callbacks.await().retired();yield();assertFalse(retired.isCompleted)
            release.countDown();withTimeout(2000) { retired.await() }
            withTimeout(2000) { other.awaitRetired() }
        } finally { release.countDown();scope.close();other.close();requests.close() }
    }
    @Test fun timeoutAndReplacementDoNotRetireALiveRemoteCall()=runBlocking {
        val callback=CompletableDeferred<InputPeerCallback>()
        val peer=Peer { _,cb -> callback.complete(cb) }
        val requests=InputPeerRequests();val owner=InputRequestScope()
        try {
            val call=async(Dispatchers.Default) { runCatching { requests.execute(peer,owner,"pending",System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(100)) } }
            val cb=withTimeout(2000) { callback.await() }
            assertTrue(call.await().exceptionOrNull() is TimeoutException)
            requests.invalidate(peer,false)
            val retired=async { owner.awaitRetired() };yield();assertFalse(retired.isCompleted)
            cb.complete("late");yield();assertFalse(retired.isCompleted)
            peer.alive=false;requests.invalidate(peer,true)
            withTimeout(2000) { retired.await() }
            cb.retired();cb.complete("duplicate")
        } finally { owner.close();requests.close() }
    }
    @Test fun perPeerBudgetLeavesCapacityForOtherPeersAndQueuedCancellationDoesNotWrite()=runBlocking {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val callbacks=ConcurrentLinkedQueue<InputPeerCallback>()
        val blocked=Peer { _,cb -> callbacks.add(cb);entered.countDown();check(release.await(5,TimeUnit.SECONDS));cb.retired() }
        val requests=InputPeerRequests();val owners=(0..7).map { InputRequestScope() }
        try {
            val pending=owners.map { owner -> async(start=CoroutineStart.UNDISPATCHED) { runCatching { requests.execute(blocked,owner,"x",until()) } } }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            val excess=InputRequestScope()
            assertTrue(runCatching { requests.execute(blocked,excess,"overload",until()) }.exceptionOrNull() is IllegalStateException)
            excess.close()
            // All eight can be registered without eight blocked worker threads.
            val fast=Peer { _,cb -> cb.complete("fast");cb.retired() }
            val other=InputRequestScope()
            assertEquals("fast",withTimeout(2000) { requests.execute(fast,other,"y",until()) })
            owners.forEach { it.close() };pending.forEach { it.await() }
            release.countDown();owners.forEach { withTimeout(2000) { it.awaitRetired() } }
            assertEquals(1,blocked.calls.get())
        } finally { release.countDown();owners.forEach { it.close() };requests.close() }
    }
    @Test fun bindingsDiscoverOncePerActionAndOnlyRevalidateSelectedPeerAcrossActions()=runBlocking {
        val probes=AtomicInteger();val writes=AtomicInteger();val others=AtomicInteger()
        val selected=Peer { payload,cb ->
            if(Wire.json.parseToJsonElement(payload).jsonObject["command"]!!.jsonPrimitive.content=="probe") {
                probes.incrementAndGet();cb.complete("{\"available\":true}")
            } else { writes.incrementAndGet();cb.complete("{\"accepted\":true}") }
            cb.retired()
        }
        val unused=Peer { _,cb -> others.incrementAndGet();cb.complete("{\"available\":false}");cb.retired() }
        val bindings=InputTargetBindings { 0 };val owner=InputRequestScope()
        val identity=HookPeerIdentity(10001,101,0,"example",setOf("example"))
        val target=InputNodeReference(0,0,1,1,"11","example")
        try {
            bindings.attach(identity,selected);bindings.attach(identity.copy(pid=102),unused)
            val binding=requireNotNull(bindings.prepare(target,owner,RunToken()))
            repeat(20) { assertTrue(bindings.text(binding,buildJsonObject { put("command","text");put("text","字") },owner,RunToken())["accepted"]!!.jsonPrimitive.boolean) }
            assertEquals(1,probes.get());assertEquals(1,others.get());assertEquals(20,writes.get())
            assertSame(binding,bindings.prepare(target,owner,RunToken()))
            assertEquals(2,probes.get());assertEquals(1,others.get())
            bindings.changed(0,1);bindings.prepare(target,owner,RunToken())
            assertEquals(3,probes.get());assertEquals(2,others.get())
            bindings.attach(identity,unused)
            assertTrue(runCatching { bindings.text(binding,buildJsonObject { put("command","text") },owner,RunToken()) }.isFailure)
        } finally { owner.close();withTimeout(2000) { owner.awaitRetired() };bindings.close() }
    }
    @Test fun editorProbeIsSpecificAndCannotAuthorizeOrdinaryTextOrAnotherEdit()=runBlocking {
        val observed=CopyOnWriteArrayList<String?>()
        val peer=Peer { payload,cb ->
            val request=Wire.json.parseToJsonElement(payload).jsonObject
            val edit=request["editAction"]?.jsonPrimitive?.content
            observed.add(edit)
            assertEquals(edit!=null,request["editing"]?.jsonPrimitive?.booleanOrNull==true)
            cb.complete("{\"available\":${edit=="COPY" || edit=="PASTE"}}")
            cb.retired()
        }
        val bindings=InputTargetBindings { 0 };val scope=InputRequestScope()
        val identity=HookPeerIdentity(10001,101,0,"example",setOf("example"))
        val target=InputNodeReference(0,0,1,1,"11","example")
        try {
            bindings.attach(identity,peer)
            val copy=requireNotNull(bindings.prepare(target,scope,RunToken(),"COPY"))
            val paste=requireNotNull(bindings.prepare(target,scope,RunToken(),"PASTE"))
            assertNotSame(copy,paste)
            assertNull(bindings.prepare(target,scope,RunToken()))
            assertNull(bindings.prepare(target,scope,RunToken(),"SELECT_ALL"))
            assertSame(copy,bindings.prepare(target,scope,RunToken(),"COPY"))
            assertSame(paste,bindings.prepare(target,scope,RunToken(),"PASTE"))
            bindings.changed(0,1)
            assertNotSame(copy,bindings.prepare(target,scope,RunToken(),"COPY"))
            assertNotSame(paste,bindings.prepare(target,scope,RunToken(),"PASTE"))
            assertEquals(listOf("COPY","PASTE",null,"SELECT_ALL","COPY","PASTE","COPY","PASTE"),observed)
        } finally { scope.close();withTimeout(2000) { scope.awaitRetired() };bindings.close() }
    }
    @Test fun queuedAppCancellationRemovesRunnableAndRejectsLateDuplicate() {
        val main=ConcurrentLinkedQueue<Runnable>();val edits=AtomicInteger();val reply=LinkedBlockingQueue<Result<String>>()
        val queue=ApplicationInputQueue({ main.add(it);true },{ main.remove(it) })
        try {
            queue.submit("queued",until(),{ edits.incrementAndGet();"wrong" },reply::add)
            queue.cancel("queued")
            assertTrue(requireNotNull(reply.poll(2,TimeUnit.SECONDS)).isFailure)
            assertTrue(main.isEmpty());assertEquals(0,edits.get())
            // A second FIFO reply runs only after the cancelled request's callback has returned
            // and its ID has moved from in-flight (silently coalesced) to retired (rejected).
            val barrier = CompletableFuture<Result<String>>()
            queue.submit("expired", System.nanoTime(), { error("expired request ran") }, barrier::complete)
            assertTrue(barrier.get(2, TimeUnit.SECONDS).exceptionOrNull() is TimeoutException)
            queue.submit("queued",until(),{ edits.incrementAndGet();"wrong" },reply::add)
            assertTrue(requireNotNull(reply.poll(2,TimeUnit.SECONDS)).exceptionOrNull() is IllegalStateException)
            assertTrue(main.isEmpty())
            assertEquals(0,edits.get())
        } finally {
            queue.close()
            assertTrue(queue.awaitClosed(2000))
        }
    }
    @Test fun suspendedConnectionStepsKeepInputOrderAndQueuedCancellationDoesNotWrite() {
        val main=LinkedBlockingQueue<Runnable>();val connection=LinkedBlockingQueue<Runnable>()
        val operations=CopyOnWriteArrayList<String>();val first=CompletableFuture<Result<String>>();val next=CompletableFuture<Result<String>>()
        val queue=ApplicationInputQueue({main.add(it);true},{main.remove(it)})
        try {
            queue.submitSuspending("first",until(),{ scope ->
                scope.onThread({connection.add(it);true},{connection.remove(it)}) { operations.add("first");"first" }
            },first::complete)
            queue.submit("next",until(),{operations.add("next");"next"},next::complete)
            main.take().run();main.take().run()
            assertEquals(1,connection.size);assertTrue(operations.isEmpty());assertFalse(next.isDone)
            queue.cancel("first")
            assertTrue(connection.isEmpty());assertTrue(first.get(2,TimeUnit.SECONDS).isFailure)
            main.take().run();assertEquals("next",next.get(2,TimeUnit.SECONDS).getOrThrow())
            assertEquals(listOf("next"),operations)
        } finally {queue.close();assertTrue(queue.awaitClosed(2000))}
    }
    @Test fun cancelledConnectionRunnableCannotWriteEvenWhenRemovalFails() {
        val main=LinkedBlockingQueue<Runnable>();val connection=LinkedBlockingQueue<Runnable>()
        val writes=AtomicInteger();val result=CompletableFuture<Result<String>>()
        val queue=ApplicationInputQueue({main.add(it);true},{main.remove(it)})
        try {
            queue.submitSuspending("cancel",until(),{ scope ->
                scope.onThread({connection.add(it);true},{error("controlled callback removal failure")}) {writes.incrementAndGet();"wrong"}
            },result::complete)
            main.take().run();queue.cancel("cancel")
            val failure=result.get(2,TimeUnit.SECONDS).exceptionOrNull();assertNotNull(failure)
            assertEquals(1,requireNotNull(failure).suppressed.size)
            connection.take().run();assertEquals(0,writes.get())
        } finally {queue.close();assertTrue(queue.awaitClosed(2000))}
    }
    @Test fun suspendedCallsFinishInOrderWithoutWaitingForReplyDelivery() {
        val main=LinkedBlockingQueue<Runnable>();val connection=LinkedBlockingQueue<Runnable>()
        val actions=CopyOnWriteArrayList<String>();val replies=CountDownLatch(2)
        val queue=ApplicationInputQueue({main.add(it);true},{main.remove(it)})
        try {
            for(id in listOf("a","b"))queue.submitSuspending(id,until(),{ scope ->
                scope.onThread({connection.add(it);true},{connection.remove(it)}) {actions.add(id);id}
            },{assertTrue(it.isSuccess);replies.countDown()})
            main.take().run();main.take().run();assertEquals(1,connection.size)
            connection.take().run();main.take().run();connection.take().run()
            assertTrue(replies.await(2,TimeUnit.SECONDS));assertEquals(listOf("a","b"),actions)
        } finally {queue.close();assertTrue(queue.awaitClosed(2000))}
    }
    @Test fun runningAppCancellationRetainsOwnershipUntilEditorReturns() {
        val main=LinkedBlockingQueue<Runnable>();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val reply=LinkedBlockingQueue<Result<String>>();val queue=ApplicationInputQueue({ main.add(it);true },{ main.remove(it) })
        val worker=Executors.newSingleThreadExecutor()
        try {
            queue.submit("running",until(),{ live -> entered.countDown();check(release.await(5,TimeUnit.SECONDS));live();"wrong" },reply::add)
            worker.execute(main.take());assertTrue(entered.await(2,TimeUnit.SECONDS))
            queue.cancel("running");queue.close();assertFalse(queue.isIdle());assertNull(reply.poll())
            release.countDown();assertTrue(requireNotNull(reply.poll(2,TimeUnit.SECONDS)).isFailure)
            // A delayed oneway submission to a closed endpoint still receives a terminal reply.
            queue.submit("late",until(),{ "wrong" },reply::add)
            assertTrue(requireNotNull(reply.poll(2,TimeUnit.SECONDS)).isFailure)
        } finally { release.countDown();queue.close();worker.shutdown() }
    }
    @Test fun outOfOrderAndDuplicateReceiptsCannotReleaseBeforeResultAndSendExit()=runBlocking {
        val entered=CountDownLatch(1);val leave=CountDownLatch(1)
        val callback=CompletableDeferred<InputPeerCallback>()
        val peer=Peer { _,cb -> callback.complete(cb);entered.countDown();check(leave.await(4,TimeUnit.SECONDS)) }
        val requests=InputPeerRequests();val owner=InputRequestScope()
        try {
            val pending=async { requests.execute(peer,owner,"text",until()) }
            val cb=withTimeout(2000) { callback.await() }
            val retired=async(start=CoroutineStart.UNDISPATCHED) { owner.awaitRetired() }
            cb.retired();cb.retired();yield()
            assertFalse(pending.isCompleted);assertFalse(retired.isCompleted)
            cb.complete("first");cb.complete("duplicate")
            assertEquals("first",pending.await());assertFalse(retired.isCompleted)
            leave.countDown();withTimeout(2000) { retired.await() }
        } finally { leave.countDown();owner.close();requests.close() }
    }
    @Test fun closedScopeRejectsAdmissionWithoutWritingOrRetainingRequest()=runBlocking {
        val peer=Peer { _,_ -> fail("closed action wrote to peer") }
        val requests=InputPeerRequests();val owner=InputRequestScope();owner.close()
        try {
            assertTrue(runCatching { requests.execute(peer,owner,"text",until()) }.isFailure)
            assertTrue(requests.isIdle());owner.awaitRetired();assertEquals(0,peer.calls.get())
        } finally { requests.close() }
    }
    @Test fun endpointDeathRemovesUnsentRequestsButStillWaitsForEnteredSender()=runBlocking {
        val entered=CountDownLatch(1);val leave=CountDownLatch(1)
        val peer=Peer { _,_ -> entered.countDown();check(leave.await(4,TimeUnit.SECONDS)) }
        val requests=InputPeerRequests();val first=InputRequestScope();val queued=InputRequestScope()
        try {
            val one=async(start=CoroutineStart.UNDISPATCHED) { runCatching { requests.execute(peer,first,"one",until()) } }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            val two=async(start=CoroutineStart.UNDISPATCHED) { runCatching { requests.execute(peer,queued,"two",until()) } }
            peer.alive=false;requests.invalidate(peer,true)
            assertTrue(one.await().isFailure);assertTrue(two.await().isFailure)
            withTimeout(2000) { queued.awaitRetired() }
            val retirement=async(start=CoroutineStart.UNDISPATCHED) { first.awaitRetired() }
            assertFalse(retirement.isCompleted);assertEquals(1,peer.calls.get())
            leave.countDown();withTimeout(2000) { retirement.await() }
        } finally { leave.countDown();first.close();queued.close();requests.close() }
    }
    @Test fun cachedNegativeProbeIsNotRepeatedAndOldDetachCannotRemoveReplacement()=runBlocking {
        val calls=AtomicInteger();var available=true
        val first=Peer { _,cb -> calls.incrementAndGet();cb.complete("{\"available\":$available}");cb.retired() }
        val second=Peer { _,cb -> cb.complete("{\"available\":true}");cb.retired() }
        val identity=HookPeerIdentity(10001,101,0,"example",setOf("example"))
        val target=InputNodeReference(0,0,1,1,"11","example")
        val bindings=InputTargetBindings { 0 };val scope=InputRequestScope()
        try {
            bindings.attach(identity,first);assertNotNull(bindings.prepare(target,scope,RunToken()))
            available=false;assertNull(bindings.prepare(target,scope,RunToken()));assertEquals(2,calls.get())
            bindings.attach(identity,second);bindings.remove(identity,first)
            assertNotNull(bindings.prepare(target,scope,RunToken()))
            bindings.close()
            assertTrue(runCatching { bindings.attach(identity,first) }.isFailure)
            assertTrue(runCatching { bindings.prepare(target,scope,RunToken()) }.isFailure)
        } finally { scope.close();withTimeout(2000) { scope.awaitRetired() };bindings.close() }
    }
    @Test fun rejectedReplyFloodReservesCompletionCapacityForAcceptedWork() {
        val main=ConcurrentLinkedQueue<Runnable>();val entered=CountDownLatch(1);val leave=CountDownLatch(1)
        val completed=CountDownLatch(8);val queue=ApplicationInputQueue({ main.add(it);true },{ main.remove(it) })
        try {
            repeat(8) { n -> queue.submit("accepted-$n",until(),{ "ok" }) { check(it.isSuccess);completed.countDown() } }
            queue.submit("rejected-first",until(),{ error("not admitted") }) {
                check(it.isFailure);entered.countDown();check(leave.await(4,TimeUnit.SECONDS))
            }
            assertTrue(entered.await(2,TimeUnit.SECONDS))
            repeat(55) { n -> queue.submit("rejected-$n",until(),{ error("not admitted") }) { check(it.isFailure) } }
            assertTrue(runCatching { queue.submit("over-budget",until(),{ "wrong" }) {} }.exceptionOrNull() is RejectedExecutionException)
            repeat(8) { main.remove().run() }
            assertFalse(queue.isIdle())
            leave.countDown();assertTrue(completed.await(2,TimeUnit.SECONDS))
        } finally { leave.countDown();queue.close() }
    }
    @Test fun duplicateRunningIdDoesNotPrematurelyReplyAndRemovalFailureCannotExecuteCancelledWork() {
        val main=ConcurrentLinkedQueue<Runnable>();val replies=LinkedBlockingQueue<Result<String>>();val edits=AtomicInteger()
        val queue=ApplicationInputQueue({ main.add(it);true },{ error("controlled removal failure") })
        try {
            queue.submit("one",until(),{ edits.incrementAndGet();"ok" },replies::add)
            queue.submit("one",until(),{ "duplicate" },replies::add)
            assertNull(replies.poll())
            queue.cancel("one");assertTrue(requireNotNull(replies.poll(2,TimeUnit.SECONDS)).isFailure)
            main.remove().run();assertEquals(0,edits.get());assertNull(replies.poll())
        } finally { queue.close() }
    }
    @Test fun cancelWorkerRemainsOwnedUntilItsBinderCallActuallyExits()=runBlocking {
        val cancelEntered=CountDownLatch(1);val cancelLeave=CountDownLatch(1)
        val callback=CompletableDeferred<InputPeerCallback>();val owner=InputRequestScope();val requests=InputPeerRequests()
        val peer=object:InputPeerEndpoint {
            override val alive=true
            override fun execute(id:String,payload:String,cb:InputPeerCallback) { callback.complete(cb) }
            override fun cancel(id:String) { cancelEntered.countDown();check(cancelLeave.await(4,TimeUnit.SECONDS)) }
        }
        try {
            val call=async { requests.execute(peer,owner,"text",until()) }
            val cb=withTimeout(2000) { callback.await() };call.cancelAndJoin()
            assertTrue(cancelEntered.await(2,TimeUnit.SECONDS));cb.finished("late")
            val retired=async(start=CoroutineStart.UNDISPATCHED) { owner.awaitRetired() }
            requests.close();assertFalse(retired.isCompleted);assertFalse(requests.awaitClosed(1))
            cancelLeave.countDown();withTimeout(2000) { retired.await() };assertTrue(requests.awaitClosed(2000))
        } finally { cancelLeave.countDown();owner.close();requests.close() }
    }
    @Test fun closedQueueTerminatesWorkersAndLateRejectionCannotRestartThem() {
        val main=ConcurrentLinkedQueue<Runnable>();val done=CountDownLatch(1)
        val queue=ApplicationInputQueue({ main.add(it);true },{ main.remove(it) })
        queue.submit("one",until(),{ "ok" }) { done.countDown() };main.remove().run()
        assertTrue(done.await(2,TimeUnit.SECONDS));queue.close();assertTrue(queue.awaitClosed(2000))
        var rejected=false
        queue.submit("late",until(),{ "wrong" }) { rejected=it.isFailure }
        assertTrue(rejected);assertTrue(queue.isIdle());assertTrue(queue.awaitClosed(0))
    }
    @Test fun drainNotificationWaitsForRunningWorkAndCanJoinFromAnotherWorker() {
        val main=ConcurrentLinkedQueue<Runnable>();val entered=CountDownLatch(1);val leave=CountDownLatch(1)
        val queue=ApplicationInputQueue({ main.add(it);true },{ main.remove(it) })
        val editor=Executors.newSingleThreadExecutor();val reaper=Executors.newSingleThreadExecutor()
        val notified=CompletableFuture<Boolean>()
        try {
            queue.submit("running",until(),{ entered.countDown();check(leave.await(4,TimeUnit.SECONDS));"ok" }) {}
            editor.execute(main.remove());assertTrue(entered.await(2,TimeUnit.SECONDS))
            queue.close();queue.whenDrained { reaper.execute { notified.complete(queue.awaitClosed(2000)) } }
            assertFalse(notified.isDone)
            leave.countDown();assertTrue(notified.get(3,TimeUnit.SECONDS))
            var late=false;queue.whenDrained { late=true };assertTrue(late)
        } finally { leave.countDown();queue.close();editor.shutdown();reaper.shutdown() }
    }
}
