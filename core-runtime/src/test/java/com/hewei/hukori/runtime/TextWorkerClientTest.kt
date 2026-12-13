package com.hewei.hukori.runtime

import android.content.*
import android.os.*
import com.hewei.hukori.model.*
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** Binder/control ordering fixture; process death is explicitly injected, never claimed as real. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35], manifest=Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class TextWorkerClientTest {
    private class ContextFixture:ContextWrapper(RuntimeEnvironment.getApplication()) {
        val bindings=ArrayList<Binding>()
        var bound=0
        var peak=0
        var connect=true
        var rejectOwner=false
        inner class Binding(val name:ComponentName,val connection:ServiceConnection) {
            var input:Message?=null
            var reply:Messenger?=null
            var owner=""
            var evaluations=0
            var retirements=0
            var released=false
            val endpoint=Messenger(Handler(Looper.getMainLooper()) { message ->
                reply=message.replyTo
                when(message.what) {
                    5 -> { owner=message.data.getString("owner").orEmpty(); respond(5,rejected=rejectOwner) }
                    1 -> { check(owner==message.data.getString("owner"));input=Message.obtain(message);evaluations++ }
                    3 -> { respond(3);input?.recycle();input=null }
                    4 -> { check(owner==message.data.getString("owner"));retirements++ }
                }
                true
            })
            fun respond(what:Int,value:String?=null,rejected:Boolean=false) {
                requireNotNull(reply).send(Message.obtain().apply {
                    this.what=what
                    data=Bundle().apply { putBoolean("rejected",rejected);putString("id",input?.data?.getString("id").orEmpty());if(value!=null)putString("result",value) }
                })
            }
            fun death() { connection.onServiceDisconnected(name) }
        }
        override fun bindIsolatedService(service:Intent,flags:Int,instanceName:String,executor:Executor,conn:ServiceConnection):Boolean {
            val binding=Binding(requireNotNull(service.component),conn)
            bindings+=binding;bound++;peak=maxOf(peak,bound)
            if(connect) executor.execute { conn.onServiceConnected(binding.name,binding.endpoint.binder) }
            return true
        }
        override fun bindService(service:Intent,conn:ServiceConnection,flags:Int):Boolean =
            bindIsolatedService(service,flags,"shared",Executor { Handler(Looper.getMainLooper()).post(it) },conn)
        override fun unbindService(conn:ServiceConnection) {
            val binding=bindings.single { it.connection===conn }
            check(!binding.released);binding.released=true;bound--
        }
        fun releaseAll() { bindings.filter { !it.released }.toList().forEach { it.death() };main() }
    }
    private val plan=TextCapabilities.parse(ScriptNode(provider=TextCapabilities.REGEX_CONDITION,configuration=mapOf("text" to JsonPrimitive("a"),"pattern" to JsonPrimitive("a"))))
    companion object { private fun main() { shadowOf(Looper.getMainLooper()).idle() } }
    @Test fun nanosecondDeadlinesRoundUpAndNeverBecomeEarlyHandlerTimeouts() {
        assertEquals(0L,textDeadlineDelayMillis(999,1000))
        assertEquals(0L,textDeadlineDelayMillis(1000,1000))
        assertEquals(1L,textDeadlineDelayMillis(1001,1000))
        assertEquals(1L,textDeadlineDelayMillis(1_001_000,1000))
        assertEquals(2L,textDeadlineDelayMillis(1_001_001,1000))
    }
    @Test fun endpointDeathAfterTheBudgetExpiresStillReportsTheDeadline() {
        val context=ContextFixture();val client=TextWorkerClient(context);val token=RunToken()
        try {
            val pending=client.execute(-1,plan,token);main()
            token.deadlineNanos=System.nanoTime()-1
            context.bindings.single().death();main()
            val failure=assertThrows(java.util.concurrent.ExecutionException::class.java) { pending.future.get(1,TimeUnit.SECONDS) }
            assertTrue(failure.cause is DeadlineExceeded)
            assertTrue(client.idle)
        } finally { client.close();main();context.releaseAll();assertTrue(client.awaitClosed(100)) }
    }
    @Test fun successfulRequestsReuseTheOwnedChannelOnlyAfterResultAcknowledgement() {
        val context=ContextFixture();val client=TextWorkerClient(context)
        try {
            val first=client.execute(-1,plan,RunToken());main();assertEquals(1,context.bound)
            val channel=context.bindings.single();assertEquals(1,channel.evaluations)
            channel.respond(1,"true");main()
            assertEquals(true,first.future.get(1,TimeUnit.SECONDS));assertTrue(client.idle)
            val next=client.execute(-1,plan,RunToken());main()
            assertEquals(1,context.bindings.size);assertEquals(2,channel.evaluations)
            channel.respond(1,"false");main();assertEquals(false,next.future.get(1,TimeUnit.SECONDS))
        } finally { client.close();main();context.releaseAll();assertTrue(client.awaitClosed(100));assertEquals(0,context.bound) }
    }
    @Test fun cancelledEvaluationRemainsOwnedUntilTheEndpointActuallyDies() {
        val context=ContextFixture();val client=TextWorkerClient(context);val token=RunToken()
        try {
            val pending=client.execute(-1,plan,token);main();val channel=context.bindings.single()
            token.cancelled=true;main()
            assertTrue(pending.future.isCompletedExceptionally);assertFalse(client.idle);assertEquals(1,context.bound)
            assertTrue(channel.retirements>0)
            client.close();main()
            assertFalse(client.awaitClosed(5000)) // Main must not wait for its own death callback.
            // A result arriving after cancellation cannot make this process reusable.
            channel.respond(1,"true");main();assertFalse(client.idle)
            channel.death();main();assertTrue(client.idle);assertEquals(0,context.bound)
        } finally { client.close();main();context.releaseAll();assertTrue(client.awaitClosed(100)) }
    }
    @Test fun switchingUsersCannotGrowThePoolWhileAnOldProcessIsRetiring() {
        val context=ContextFixture();val client=TextWorkerClient(context)
        try {
            for(user in -1 downTo -4) {
                val run=client.execute(user,plan,RunToken());main()
                context.bindings.last().respond(1,"true");main();assertEquals(true,run.future.get(1,TimeUnit.SECONDS))
            }
            assertEquals(4,context.bound)
            val fifth=client.execute(-5,plan,RunToken());main()
            assertEquals(4,context.bindings.size);assertFalse(fifth.future.isDone)
            val retiring=context.bindings.single { it.retirements>0 };retiring.death();main()
            assertEquals(5,context.bindings.size);assertEquals(4,context.peak);assertEquals(4,context.bound)
            context.bindings.last().respond(1,"true");main();assertEquals(true,fifth.future.get(1,TimeUnit.SECONDS))
        } finally { client.close();main();context.releaseAll();assertTrue(client.awaitClosed(100));assertEquals(0,context.bound) }
    }
    @Test fun closeBeforeDispatchNeverStartsOrRetainsABinding() {
        val context=ContextFixture();val client=TextWorkerClient(context)
        val pending=client.execute(-1,plan,RunToken())
        client.close();main()
        assertTrue(pending.future.isCompletedExceptionally);assertTrue(context.bindings.isEmpty())
        assertTrue(client.awaitClosed(100))
        assertThrows(IllegalStateException::class.java) { client.execute(-1,plan,RunToken()) }
    }
    @Test fun anInfiniteEvaluationDeadlineDoesNotLeaveAStalledBindPendingForever() {
        val context=ContextFixture().apply { connect=false };val client=TextWorkerClient(context)
        try {
            val pending=client.execute(-1,plan,RunToken());main()
            assertFalse(pending.future.isDone);assertEquals(1,context.bound)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
            assertTrue(pending.future.isCompletedExceptionally);assertEquals(0,context.bound)
            // A late bind callback cannot revive the retired channel or submit work.
            val binding=context.bindings.single()
            binding.connection.onServiceConnected(binding.name,binding.endpoint.binder);main()
            assertEquals(0,binding.evaluations);assertTrue(client.idle)
        } finally { client.close();main();assertTrue(client.awaitClosed(100)) }
    }
    @Test @Config(sdk=[28]) fun sharedServiceRejectionUnbindsWithoutRetiringAnotherOwner() {
        val context=ContextFixture().apply { rejectOwner=true };val client=TextWorkerClient(context)
        try {
            val pending=client.execute(-1,plan,RunToken());main()
            assertTrue(pending.future.isCompletedExceptionally)
            val binding=context.bindings.single()
            assertEquals(0,binding.evaluations);assertEquals(0,binding.retirements)
            assertEquals(0,context.bound);assertTrue(client.idle)
        } finally { client.close();main();assertTrue(client.awaitClosed(100)) }
    }

    @Test fun inputSelectorBatchesShareTheTextPoolAndCancellationWaitsForRealDeath() {
        val context=ContextFixture();val client=TextWorkerClient(context)
        val token=RunToken()
        try {
            val literal=client.execute(-1,plan,RunToken());main()
            val channel=context.bindings.single();channel.respond(1,"true");main()
            assertEquals(true,literal.future.get(1,TimeUnit.SECONDS))
            val raw="{\"text\":{},\"description\":{},\"rows\":[]}"
            val match=client.executeRaw(-1,InputTargetMatchProtocol.PROVIDER,raw,token);main()
            assertEquals(1,context.bindings.size)
            assertEquals(InputTargetMatchProtocol.PROVIDER,channel.input!!.data.getString("provider"))
            assertEquals(raw,channel.input!!.data.getString("configuration"))
            token.cancelled=true;main()
            assertTrue(match.future.isCompletedExceptionally);assertFalse(client.idle)
            channel.respond(1,"{\"evaluated\":0,\"matches\":[]}");main()
            assertFalse(client.idle)
            channel.death();main();assertTrue(client.idle);assertEquals(0,context.bound)
        } finally {client.close();main();context.releaseAll();assertTrue(client.awaitClosed(100))}
    }

}
