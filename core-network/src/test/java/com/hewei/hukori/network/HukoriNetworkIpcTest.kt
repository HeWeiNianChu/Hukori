package com.hewei.hukori.network

import android.os.ParcelFileDescriptor
import android.os.RemoteException
import com.hewei.hukori.ipc.*
import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

/** Inert Binder stubs and real client dispatch; does not claim Android Binder/FD verification. */
class HukoriNetworkIpcTest {
    private class Host:IHukoriNetworkHost.Stub() {
        lateinit var callback:IHukoriNetworkCallback
        var unknown=false
        val cancels=AtomicInteger()
        override fun getVersion()=HukoriNetworkIpc.VERSION
        override fun invoke(id:String,operation:String,payload:String,file:ParcelFileDescriptor?,callback:IHukoriNetworkCallback) {
            this.callback=callback
            if(unknown)throw RemoteException()
        }
        override fun cancel(id:String) { cancels.incrementAndGet() }
        fun event(kind:String,payload:String="{}",id:String="request")=callback.event(id,kind,payload,null)
    }
    private class Lane:Executor {
        val work=ConcurrentLinkedQueue<Runnable>()
        override fun execute(command:Runnable) { work.add(command) }
        fun drain() { while(true)(work.poll() ?: return).run() }
    }
    @Test fun cancellationWaitsForActualTerminalReply() {
        val lane=Lane();val host=Host();val finished=CompletableFuture<Result<HukoriNetworkReply>>()
        val call=HukoriNetworkPeerClient(lane,0).call(host,"request","TRANSFER","{}") { finished.complete(it) }
        call.close();assertEquals(1,host.cancels.get());assertFalse(finished.isDone)
        host.event("error",Wire.json.encodeToString(HukoriNetworkError("CANCELLED","fixture")));lane.drain()
        assertTrue(finished.get().isFailure)
    }
    @Test fun malformedProgressCancelsOnlyItsCallWithoutClaimingPrematureExit() {
        val lane=Lane();val host=Host();val finished=CompletableFuture<Result<HukoriNetworkReply>>()
        HukoriNetworkPeerClient(lane,0).call(host,"request","TRANSFER","{}",progress={ error("progress fixture") }) { finished.complete(it) }
        host.event("progress");lane.drain();assertEquals(1,host.cancels.get());assertFalse(finished.isDone)
        host.event("transferred");lane.drain();assertTrue(finished.get().isFailure)
    }
    @Test fun uncertainInvokeDeliveryKeepsOwnershipUntilThePeerActuallyExits() {
        val lane=Lane();val host=Host().apply { unknown=true };val finished=CompletableFuture<Result<HukoriNetworkReply>>()
        HukoriNetworkPeerClient(lane,0).call(host,"request","COMMIT","{}") { finished.complete(it) }
        assertEquals(1,host.cancels.get());assertFalse(finished.isDone)
        host.event("error",Wire.json.encodeToString(HukoriNetworkError("CANCELLED","fixture")));lane.drain()
        assertEquals("IPC_DELIVERY_UNKNOWN",(finished.get().exceptionOrNull() as HukoriNetworkException).code)
    }
    @Test fun coalescedFinalCheckpointPrecedesTerminalAndDeliveryHappensOnce() {
        val lane=Lane();val host=Host();val events=ArrayList<String>()
        HukoriNetworkPeerClient(lane,0).call(host,"request","TRANSFER","{}",progress={ events+=it.payload }) { events+="terminal" }
        host.event("progress","one");host.event("progress","two");host.event("transferred");host.event("transferred")
        // Deliberately run the terminal worker first.
        val progress=lane.work.remove();lane.drain();progress.run()
        assertEquals(listOf("two","terminal"),events)
    }
    @Test fun wrongRequestDoesNotConsumeTheExpectedReply() {
        val lane=Lane();val host=Host();val count=AtomicInteger()
        HukoriNetworkPeerClient(lane,0).call(host,"request","HTTP","{}") { count.incrementAndGet();throw IllegalStateException("observer") }
        host.event("http",id="another");lane.drain();assertEquals(0,count.get())
        host.event("http");host.event("http");lane.drain();assertEquals(1,count.get())
    }
    @Test fun encodingStopsAtByteBudgetInsteadOfBuildingAnUnboundedResultString() {
        val value=listOf("x".repeat(512),"y".repeat(512))
        assertEquals(value,Wire.json.decodeFromString<List<String>>(HukoriNetworkIpc.encode(value,2048)))
        assertEquals("RESULT_TOO_LARGE",assertThrows(HukoriNetworkException::class.java) { HukoriNetworkIpc.encode(value,1024) }.code)
    }
    @Test fun aConfirmedSuccessfulTerminalResolvesAmbiguousSubmissionWithoutReplay() {
        val lane=Lane();val host=Host().apply { unknown=true };val finished=CompletableFuture<Result<HukoriNetworkReply>>()
        HukoriNetworkPeerClient(lane,0).call(host,"request","COMMIT","{}") { finished.complete(it) }
        assertFalse(finished.isDone);assertEquals(1,host.cancels.get())
        host.event("saved","{\"uri\":\"content://fixture/saved\"}");lane.drain()
        assertTrue(finished.get().isSuccess);assertEquals("saved",finished.get().getOrThrow().kind)
        assertEquals("{\"uri\":\"content://fixture/saved\"}",finished.get().getOrThrow().payload)
    }

}
