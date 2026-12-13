package com.hewei.hukori.network

import android.os.ParcelFileDescriptor
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import org.junit.*
import org.junit.Assert.*
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Real coordinator/peer-client flow, inert Android Binder stubs; not an Android IPC/device test. */
class HukoriDownloadCoordinatorTest {
    private val control = Executors.newSingleThreadExecutor()
    private val replies = Executors.newFixedThreadPool(2)
    private val rows = ConcurrentHashMap<String,HukoriDownloadRecord>()
    private val requests = LinkedBlockingQueue<Request>()
    private val cancels = LinkedBlockingQueue<String>()
    private val scheduled = AtomicInteger()
    private data class Request(val id:String,val operation:String,val payload:String,val callback:IHukoriNetworkCallback) {
        fun error(code:String="CANCELLED") { callback.event(id,"error",Wire.json.encodeToString(HukoriNetworkError(code,"fixture")),null) }
        fun saved() {
            val open=Wire.json.decodeFromString<HukoriStorageOpen>(payload)
            callback.event(id,"saved",Wire.json.encodeToString(HukoriStorageLease(open.taskId,"token","digest",open.spec.destination,
                "/owned/fixture","key",published=true,size=12,phase=HukoriPublicationPhase.PUBLISHED,uri="content://fixture/result")),null)
        }
    }
    private val host=object:IHukoriNetworkHost.Stub() {
        override fun getVersion()=HukoriNetworkIpc.VERSION
        override fun invoke(id:String,operation:String,payload:String,file:ParcelFileDescriptor?,callback:IHukoriNetworkCallback) { requests.put(Request(id,operation,payload,callback)) }
        override fun cancel(id:String) { cancels.put(id) }
    }
    private val coordinator = newCoordinator()
    private fun newCoordinator(stoppedAt: Long = 0) = HukoriDownloadCoordinator(object:HukoriDownloadStore {
        override fun tasks()=rows.values.toList()
        override fun save(record:HukoriDownloadRecord) { rows[record.snapshot.id]=record }
        override fun removeTask(id:String) { rows.remove(id) }
    },control,replies,{ host to 0 },{ _,_ -> scheduled.incrementAndGet();true },{}, {}, userStoppedAt = stoppedAt)
    private fun spec()=HukoriDownloadSpec(request=HukoriHttpRequestSpec(url="https://example.invalid/file",outputs=emptyList()))
    private fun perform(id:String=UUID.randomUUID().toString(),spec:HukoriDownloadSpec):CompletableFuture<Pair<String,String>> {
        val result=CompletableFuture<Pair<String,String>>()
        coordinator.perform(id,spec,object:IHukoriNetworkCallback.Stub() {
            override fun event(requestId:String,kind:String,payload:String,file:ParcelFileDescriptor?) { result.complete(kind to payload) }
        })
        return result
    }
    private fun next()=requests.poll(5,TimeUnit.SECONDS) ?: error("missing backend request")
    private fun closeCoordinator():CompletableFuture<Unit> = CompletableFuture<Unit>().also { future -> coordinator.close { future.complete(Unit) } }
    @After fun cleanup() { closeCoordinator().get(5,TimeUnit.SECONDS);replies.shutdown();control.shutdown();assertTrue(replies.awaitTermination(5,TimeUnit.SECONDS));assertTrue(control.awaitTermination(5,TimeUnit.SECONDS)) }
    @Test fun malformedReplyOnlyFailsItsOwnTask() {
        val first=perform(spec=spec());val a=next()
        val second=perform(spec=spec());val b=next()
        a.callback.event(a.id,"opened","not-json",null)
        assertEquals(HukoriDownloadState.FAILED,Wire.json.decodeFromString<HukoriDownloadTaskSnapshot>(first.get(5,TimeUnit.SECONDS).second).state)
        assertFalse(second.isDone);assertTrue(cancels.isEmpty())
        b.saved()
        assertEquals(HukoriDownloadState.COMPLETED,Wire.json.decodeFromString<HukoriDownloadTaskSnapshot>(second.get(5,TimeUnit.SECONDS).second).state)
    }
    @Test fun pauseDoesNotPermitResumeBeforeTheActualPeerExit() {
        val id=UUID.randomUUID().toString();val waiting=perform(id,spec());val open=next()
        val paused=perform(spec=HukoriDownloadSpec(operation=HukoriDownloadOperation.PAUSE,taskId=id)).get(5,TimeUnit.SECONDS)
        assertEquals(HukoriDownloadState.PAUSED,Wire.json.decodeFromString<HukoriDownloadTaskSnapshot>(paused.second).state)
        assertEquals(open.id,cancels.poll(5,TimeUnit.SECONDS))
        assertEquals("error",perform(spec=HukoriDownloadSpec(operation=HukoriDownloadOperation.RESUME,taskId=id)).get(5,TimeUnit.SECONDS).first)
        val lateWait = perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.WAIT, taskId = id))
        query(id) // FIFO barrier: the late WAIT has been admitted.
        assertFalse(waiting.isDone); assertFalse(lateWait.isDone)
        open.error(); waiting.get(5,TimeUnit.SECONDS)
        assertEquals(HukoriDownloadState.PAUSED, Wire.json.decodeFromString<HukoriDownloadTaskSnapshot>(lateWait.get(5,TimeUnit.SECONDS).second).state)
        assertEquals("snapshot",perform(spec=HukoriDownloadSpec(operation=HukoriDownloadOperation.RESUME,taskId=id)).get(5,TimeUnit.SECONDS).first)
        assertEquals(1,scheduled.get())
    }
    @Test fun closingRetainsOwnersUntilBackendCancellationCompletes() {
        perform(spec=spec());val open=next()
        val closed=closeCoordinator()
        assertEquals(open.id,cancels.poll(5,TimeUnit.SECONDS));assertFalse(closed.isDone)
        open.error()
        val abort=next();assertEquals("ABORT",abort.operation)
        val request=Wire.json.decodeFromString<HukoriStorageAbort>(abort.payload)
        assertTrue(request.token.isBlank());assertTrue(request.requestDigest.isNotBlank());assertFalse(closed.isDone)
        abort.callback.event(abort.id,"done","",null)
        closed.get(5,TimeUnit.SECONDS)
    }
    @Test fun cancellationRetainsWaitersAndJobOwnerUntilStorageAbortExits() {
        val id = UUID.randomUUID().toString()
        perform(id, spec().copy(mode = HukoriDownloadMode.BACKGROUND)).get(5, TimeUnit.SECONDS)
        val job = startJob(id, "cancel-owner")
        val open = next()
        val early = perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.WAIT, taskId = id))
        perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.CANCEL, taskId = id)).get(5, TimeUnit.SECONDS)
        assertEquals(open.id, cancels.poll(5, TimeUnit.SECONDS))
        open.error()
        val abort = next(); assertEquals("ABORT", abort.operation)
        try {
            val late = perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.WAIT, taskId = id))
            assertEquals("error", perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.FORGET, taskId = id)).get(5, TimeUnit.SECONDS).first)
            query(id)
            assertFalse(early.isDone); assertFalse(late.isDone); assertFalse(job.isDone)
            assertTrue(requests.isEmpty()) // FORGET never starts a competing ABORT.
            val independent = perform(spec = spec())
            next().saved()
            assertEquals(HukoriDownloadState.COMPLETED, Wire.json.decodeFromString<HukoriDownloadTaskSnapshot>(independent.get(5, TimeUnit.SECONDS).second).state)
            abort.callback.event(abort.id, "done", "", null)
            listOf(early, late).forEach { waiting ->
                val result = Wire.json.decodeFromString<HukoriDownloadTaskSnapshot>(waiting.get(5, TimeUnit.SECONDS).second)
                assertEquals(HukoriDownloadState.CANCELLED, result.state); assertNull(result.error)
            }
            assertFalse(job.get(5, TimeUnit.SECONDS))
            val forget = perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.FORGET, taskId = id))
            val cleanup = next(); assertEquals("ABORT", cleanup.operation)
            cleanup.callback.event(cleanup.id, "done", "", null)
            assertEquals("snapshot", forget.get(5, TimeUnit.SECONDS).first)
            assertFalse(rows.containsKey(id))
        } finally { abort.callback.event(abort.id, "done", "", null) }
    }
    @Test fun inactiveCancellationWaitsForCleanupAndFailedCleanupCanBeExplicitlyRetried() {
        val id = UUID.randomUUID().toString()
        val original = spec()
        rows[id] = HukoriDownloadRecord(original, HukoriDownloadTaskSnapshot(id, "owned", state = HukoriDownloadState.PAUSED),
            lease = "persisted-token", storageAttempted = true)
        perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.CANCEL, taskId = id)).get(5, TimeUnit.SECONDS)
        val abort = next(); assertEquals("ABORT", abort.operation)
        try {
            val waiting = perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.WAIT, taskId = id))
            val repeatedCreate = perform(id, original)
            query(id)
            assertFalse(waiting.isDone); assertFalse(repeatedCreate.isDone)
            assertEquals("error", perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.FORGET, taskId = id)).get(5, TimeUnit.SECONDS).first)
            perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.CANCEL, taskId = id)).get(5, TimeUnit.SECONDS)
            assertTrue(requests.isEmpty()) // Repeated cancellation is idempotent while cleanup runs.
            abort.error("STORAGE_IO")
            listOf(waiting, repeatedCreate).forEach { result ->
                val snapshot = Wire.json.decodeFromString<HukoriDownloadTaskSnapshot>(result.get(5, TimeUnit.SECONDS).second)
                assertEquals(HukoriDownloadState.CANCELLED, snapshot.state)
                assertEquals("CLEANUP_FAILED", snapshot.error?.code)
            }
            assertTrue(rows.containsKey(id))
            val forget = perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.FORGET, taskId = id))
            val retry = next(); assertEquals("ABORT", retry.operation)
            retry.callback.event(retry.id, "done", "", null)
            assertEquals("snapshot", forget.get(5, TimeUnit.SECONDS).first)
            assertFalse(rows.containsKey(id))
        } finally { abort.error("STORAGE_IO") }
    }
    @Test fun repeatedCreateCannotLeaveAWaiterBehindAnInFlightForget() {
        val id = UUID.randomUUID().toString(); val original = spec()
        val created = perform(id, original); next().saved(); created.get(5, TimeUnit.SECONDS)
        val forget = perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.FORGET, taskId = id))
        val abort = next()
        try {
            assertEquals("error", perform(id, original).get(5, TimeUnit.SECONDS).first)
            assertFalse(forget.isDone)
            abort.callback.event(abort.id, "done", "", null)
            assertEquals("snapshot", forget.get(5, TimeUnit.SECONDS).first)
            assertFalse(rows.containsKey(id))
        } finally { abort.callback.event(abort.id, "done", "", null) }
    }
    @Test fun closeWaitsForInactiveCancellationCleanup() {
        val id = UUID.randomUUID().toString()
        rows[id] = HukoriDownloadRecord(spec(), HukoriDownloadTaskSnapshot(id, "owned", state = HukoriDownloadState.PAUSED),
            lease = "persisted-token", storageAttempted = true)
        perform(spec = HukoriDownloadSpec(operation = HukoriDownloadOperation.CANCEL, taskId = id)).get(5, TimeUnit.SECONDS)
        val abort = next()
        try {
            val closed = closeCoordinator()
            control.submit {}.get(5, TimeUnit.SECONDS)
            assertFalse(closed.isDone)
            abort.callback.event(abort.id, "done", "", null)
            closed.get(5, TimeUnit.SECONDS)
        } finally { abort.callback.event(abort.id, "done", "", null) }
    }
    @Test fun backgroundAcceptanceIsDurableAndRepeatedIdDoesNotScheduleAgain() {
        val id=UUID.randomUUID().toString();val config=spec().copy(mode=HukoriDownloadMode.BACKGROUND)
        perform(id,config).get(5,TimeUnit.SECONDS)
        assertNotNull(rows[id]);assertEquals(1,scheduled.get());assertTrue(requests.isEmpty())
        perform(id,config).get(5,TimeUnit.SECONDS)
        assertEquals(1,scheduled.get())
    }
    @Test fun recoveryDoesNotRestartAnExplicitPauseOrSystemStop() {
        val paused=spec().copy(mode=HukoriDownloadMode.BACKGROUND)
        val id=UUID.randomUUID().toString();perform(id,paused).get(5,TimeUnit.SECONDS)
        perform(spec=HukoriDownloadSpec(operation=HukoriDownloadOperation.PAUSE,taskId=id)).get(5,TimeUnit.SECONDS)
        val done=CompletableFuture<Unit>();coordinator.recover { done.complete(Unit) };done.get(5,TimeUnit.SECONDS)
        assertEquals(1,scheduled.get());assertTrue(requests.isEmpty())
    }
    @Test fun realReadinessAfterReloadKeepsCheckpointAndOnlySchedulesEligibleWork() {
        val original = spec().copy(mode = HukoriDownloadMode.BACKGROUND)
        val checkpoint = HukoriDownloadCheckpoint(etag = "owned-version", total = 100,
            segments = listOf(HukoriDownloadSegment(0, 99, 40)))
        rows["interrupted"] = HukoriDownloadRecord(original,
            HukoriDownloadTaskSnapshot("interrupted", state = HukoriDownloadState.RUNNING, downloadedBytes = 40), checkpoint)
        for (state in listOf(HukoriDownloadState.PAUSED, HukoriDownloadState.STOPPED, HukoriDownloadState.COMPLETED))
            rows[state.name] = HukoriDownloadRecord(original, HukoriDownloadTaskSnapshot(state.name, state = state))
        rows["disabled"] = HukoriDownloadRecord(original.copy(automaticRecovery = false),
            HukoriDownloadTaskSnapshot("disabled", state = HukoriDownloadState.RUNNING), checkpoint)
        recoverEvent()
        assertEquals(1, scheduled.get())
        assertTrue(requests.isEmpty()) // The actual OS job must start before transport work.
        assertEquals(checkpoint, rows["interrupted"]!!.checkpoint)
        assertEquals(40, rows["interrupted"]!!.snapshot.downloadedBytes)
        assertEquals("PROCESS_INTERRUPTED", rows["interrupted"]!!.snapshot.error!!.code)
        assertEquals(HukoriDownloadState.STOPPED, rows[HukoriDownloadState.STOPPED.name]!!.snapshot.state)
        val job = startJob("interrupted", "replacement")
        val open = next(); open.saved()
        assertFalse(job.get(5, TimeUnit.SECONDS))
        assertEquals(HukoriDownloadState.COMPLETED, query("interrupted").state)
    }
    @Test fun historicalUserStopWinsOverADurableRunningCheckpoint() {
        rows["stopped"] = HukoriDownloadRecord(spec().copy(mode = HukoriDownloadMode.BACKGROUND),
            HukoriDownloadTaskSnapshot("stopped", state = HukoriDownloadState.RUNNING, updatedAt = 100))
        val restored = newCoordinator(stoppedAt = 200)
        try {
            val done = CompletableFuture<Unit>()
            restored.recover { done.complete(Unit) }; done.get(5, TimeUnit.SECONDS)
            assertEquals(0, scheduled.get()); assertTrue(requests.isEmpty())
            assertEquals(HukoriDownloadState.STOPPED, rows["stopped"]!!.snapshot.state)
            assertFalse(rows["stopped"]!!.recoverable)
        } finally {
            val closed = CompletableFuture<Unit>(); restored.close { closed.complete(Unit) }
            closed.get(5, TimeUnit.SECONDS)
        }
    }
    @Test fun aLateReadinessEventCannotReviveAClosedCoordinator() {
        rows["interrupted"] = HukoriDownloadRecord(spec().copy(mode = HukoriDownloadMode.BACKGROUND),
            HukoriDownloadTaskSnapshot("interrupted", state = HukoriDownloadState.RUNNING))
        closeCoordinator().get(5, TimeUnit.SECONDS)
        recoverEvent()
        assertEquals(0, scheduled.get()); assertTrue(requests.isEmpty())
    }
    private fun startJob(id:String,token:String):CompletableFuture<Boolean> = CompletableFuture<Boolean>().also { result ->
        coordinator.startJob(id,token) { result.complete(it) }
    }
    private fun recoverEvent() {
        val done=CompletableFuture<Unit>();coordinator.recover { done.complete(Unit) };done.get(5,TimeUnit.SECONDS)
    }
    private fun query(id:String)=Wire.json.decodeFromString<HukoriDownloadTaskSnapshot>(perform(spec=HukoriDownloadSpec(
        operation=HukoriDownloadOperation.QUERY,taskId=id)).get(5,TimeUnit.SECONDS).second)
    @Test fun availabilityBeforeOldFailureIsConsumedOnceAfterTheActualExit() {
        val id=UUID.randomUUID().toString()
        perform(id,spec().copy(mode=HukoriDownloadMode.BACKGROUND)).get(5,TimeUnit.SECONDS)
        val first=startJob(id,"first");val open=next()
        recoverEvent();assertFalse(first.isDone);assertTrue(requests.isEmpty());assertEquals(1,scheduled.get())
        open.error("NETWORK_UNAVAILABLE")
        assertTrue(first.get(5,TimeUnit.SECONDS));assertEquals(HukoriDownloadState.WAITING_NETWORK,query(id).state)
        // The OS owns the requested retry; no parallel schedule was issued while it was running.
        assertEquals(1,scheduled.get())
        val second=startJob(id,"second");next().error("NETWORK_UNAVAILABLE")
        assertFalse(second.get(5,TimeUnit.SECONDS));assertTrue(requests.isEmpty())
    }
    @Test fun replacementOsOwnerWaitsForOldPeerExitAndIgnoresStaleStop() {
        val id=UUID.randomUUID().toString()
        perform(id,spec().copy(mode=HukoriDownloadMode.BACKGROUND)).get(5,TimeUnit.SECONDS)
        val first=startJob(id,"first");val old=next()
        coordinator.stopJob(id,"first",false)
        assertEquals(HukoriDownloadState.INTERRUPTED,query(id).state)
        assertEquals(old.id,cancels.poll(5,TimeUnit.SECONDS))
        val replacement=startJob(id,"replacement")
        coordinator.stopJob(id,"first",true)
        assertEquals(HukoriDownloadState.INTERRUPTED,query(id).state)
        assertFalse(replacement.isDone);assertTrue(requests.isEmpty())
        old.error()
        val fresh=next();assertFalse(replacement.isDone);assertFalse(first.isDone)
        fresh.saved();assertFalse(replacement.get(5,TimeUnit.SECONDS))
        assertEquals(HukoriDownloadState.COMPLETED,query(id).state)
    }
    @Test fun aRememberedAvailabilityEventCannotUndoExplicitPause() {
        val id=UUID.randomUUID().toString()
        perform(id,spec().copy(mode=HukoriDownloadMode.BACKGROUND)).get(5,TimeUnit.SECONDS)
        val finished=startJob(id,"owner");val open=next();recoverEvent()
        perform(spec=HukoriDownloadSpec(operation=HukoriDownloadOperation.PAUSE,taskId=id)).get(5,TimeUnit.SECONDS)
        open.error("NETWORK_UNAVAILABLE")
        assertFalse(finished.get(5,TimeUnit.SECONDS));assertEquals(HukoriDownloadState.PAUSED,query(id).state)
        assertEquals(1,scheduled.get());assertTrue(requests.isEmpty())
    }

}
