package com.hewei.hukori.hook

import com.hewei.hukori.ipc.GenerationGate
import com.hewei.hukori.ipc.IHukoriExternalReceipt
import com.hewei.hukori.model.*
import com.hewei.hukori.runtime.BoundedEventWorker
import com.hewei.hukori.runtime.ExternalOccurrences
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class ExternalAdmissionTest {
    private fun field(module:HukoriModule,name:String):Any? =
        HukoriModule::class.java.getDeclaredField(name).apply { isAccessible=true }.get(module)
    private fun submit(module:HukoriModule,event:TriggerEvent,receive:(ExternalReceipt)->Unit) {
        try {
            HukoriModule::class.java.getDeclaredMethod("submitExternal",String::class.java,IHukoriExternalReceipt::class.java)
                .apply { isAccessible=true }.invoke(module,Wire.json.encodeToString(event),object:IHukoriExternalReceipt.Stub() {
                    override fun onChanged(receipt:String)=receive(Wire.json.decodeFromString(receipt))
                })
        } catch(error:InvocationTargetException) { throw error.targetException }
    }
    private fun cleanup(module:HukoriModule) {
        val lazy=field(module,"externalQueueDelegate") as Lazy<*>
        if(lazy.isInitialized())(lazy.value as BoundedEventWorker<*>).let { it.close();assertTrue(it.awaitClosed(2000)) }
        @Suppress("UNCHECKED_CAST")
        (field(module,"executors") as List<ScheduledThreadPoolExecutor>).forEach { it.shutdown();assertTrue(it.awaitTermination(2,TimeUnit.SECONDS)) }
    }
    private fun gate(module:HukoriModule)=field(module,"generationGate") as GenerationGate
    private fun worker(module:HukoriModule):ThreadPoolExecutor {
        val queue=(field(module,"externalQueueDelegate") as Lazy<*>).value!!
        return queue.javaClass.getDeclaredField("executor").apply { isAccessible=true }.get(queue) as ThreadPoolExecutor
    }
    private fun notifications(module:HukoriModule)=
        (field(module,"notifications\$delegate") as Lazy<*>).value as ScheduledThreadPoolExecutor
    private fun drained(module:HukoriModule) {
        worker(module).submit {}.get(3,TimeUnit.SECONDS)
        notifications(module).submit {}.get(3,TimeUnit.SECONDS)
        assertTrue((field(module,"externalOccurrences") as ExternalOccurrences).active(0).isEmpty())
        assertTrue((field(module,"externalCallbacks") as Map<*,*>).isEmpty())
        assertEquals(0L,gate(module).active)
    }
    private fun events()=listOf(
        TriggerEvent(provider=ExternalTriggers.SHARE,userId=0),
        TriggerEvent(provider=ExternalTriggers.CALL,userId=0,values=mapOf("callTag" to JsonPrimitive("audit"),"callParams" to JsonObject(emptyMap()))),
        TriggerEvent(provider=ExternalTriggers.MENU,userId=0,values=mapOf("menuId" to JsonPrimitive("audit"))),
        TriggerEvent(provider=ExternalTriggers.BROWSER,userId=0,values=ExternalTriggers.browserValues("https://example.com/audit")))

    @Test fun allExternalSourcesWithoutMatchesCompleteAndReleaseAdmission() {
        val module=HukoriModule();val receipts=LinkedBlockingQueue<ExternalReceipt>()
        try {
            for(event in events()) {
                submit(module,event) { receipts.offer(it) };drained(module)
                val receipt=requireNotNull(receipts.poll(3,TimeUnit.SECONDS))
                assertEquals(event.id,receipt.id);assertTrue(receipt.complete);assertNull(receipt.error)
                assertTrue(receipt.executions.isEmpty())
            }
        } finally { cleanup(module) }
    }
    @Test fun pausedQueueRetiresAllSourcesAndAcceptsAgainAfterResume() {
        val module=HukoriModule();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val receipts=LinkedBlockingQueue<ExternalReceipt>()
        try {
            worker(module).execute { entered.countDown();release.await(10,TimeUnit.SECONDS) }
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            val events=events();events.forEach { event -> submit(module,event) { receipts.offer(it) } }
            assertTrue(gate(module).pause());release.countDown();drained(module)
            assertEquals(events.map { it.id }.toSet(),receipts.map { it.id }.toSet())
            assertTrue(receipts.all { it.complete && it.error!=null && it.executions.isEmpty() })
            receipts.clear();gate(module).resume()
            submit(module,events().first()) { receipts.offer(it) };drained(module)
            assertNull(requireNotNull(receipts.poll()).error)
        } finally { release.countDown();cleanup(module) }
    }
    @Test fun duplicateIdCannotReplaceAnUndeliveredTerminalReceipt() {
        val module=HukoriModule();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val receipts=LinkedBlockingQueue<ExternalReceipt>()
        try {
            notifications(module).execute { entered.countDown();release.await(10,TimeUnit.SECONDS) }
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            val event=events().first();submit(module,event) { receipts.offer(it) }
            worker(module).submit {}.get(3,TimeUnit.SECONDS)
            assertTrue((field(module,"externalOccurrences") as ExternalOccurrences).active(0).isEmpty())
            assertThrows(IllegalStateException::class.java) { submit(module,event) { fail("Must preserve original callback") } }
            release.countDown();drained(module)
            assertEquals(event.id,requireNotNull(receipts.poll()).id);assertTrue(receipts.isEmpty())
        } finally { release.countDown();cleanup(module) }
    }
    @Test fun pendingReceiptCapacityIsBoundedEvenAfterOccurrencesComplete() {
        val module=HukoriModule();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val receipts=LinkedBlockingQueue<ExternalReceipt>()
        try {
            notifications(module).execute { entered.countDown();release.await(10,TimeUnit.SECONDS) }
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            repeat(64) {
                submit(module,TriggerEvent(provider=ExternalTriggers.SHARE,userId=0)) { receipts.offer(it) }
                worker(module).submit {}.get(3,TimeUnit.SECONDS)
            }
            assertTrue((field(module,"externalOccurrences") as ExternalOccurrences).active(0).isEmpty())
            assertEquals(64,(field(module,"externalCallbacks") as Map<*,*>).size)
            assertThrows(IllegalStateException::class.java) { submit(module,events().first()) { fail("Over capacity") } }
            release.countDown();drained(module)
            assertEquals(64,receipts.size);assertTrue(receipts.all { it.complete && it.error==null })
        } finally { release.countDown();cleanup(module) }
    }
    @Test fun throwingReceiptDoesNotKeepCallbackOwnership() {
        val module=HukoriModule()
        try { submit(module,events().first()) { error("owned dead recipient") };drained(module) }
        finally { cleanup(module) }
    }
    @Test fun pausedRuntimeRejectsSubmissionBeforeRegisteringAnOccurrence() {
        val module=HukoriModule()
        try {
            val gate=field(module,"generationGate") as GenerationGate
            assertTrue(gate.pause())
            assertThrows(IllegalStateException::class.java) {
                submit(module,TriggerEvent(provider=ExternalTriggers.SHARE,userId=0)) { fail("Rejected input has no callback owner") }
            }
            assertTrue((field(module,"externalOccurrences") as ExternalOccurrences).active(0).isEmpty())
            assertTrue((field(module,"externalCallbacks") as Map<*,*>).isEmpty())
        } finally { cleanup(module) }
    }
    @Test fun acceptedEventDuringPauseReceivesTerminalReceiptAndReleasesOwnership() {
        val module=HukoriModule();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val receipts=LinkedBlockingQueue<ExternalReceipt>()
        try {
            // Hold the real event worker, accept another occurrence, then pause before it executes.
            val worker=(field(module,"externalQueueDelegate") as Lazy<*>).value as BoundedEventWorker<*>
            val executor=worker.javaClass.getDeclaredField("executor").apply { isAccessible=true }.get(worker) as ThreadPoolExecutor
            executor.execute { entered.countDown();release.await(5,TimeUnit.SECONDS) }
            assertTrue(entered.await(3,TimeUnit.SECONDS))
            val event=TriggerEvent(provider=ExternalTriggers.SHARE,userId=0)
            submit(module,event) { receipts.offer(it) }
            val occurrences=field(module,"externalOccurrences") as ExternalOccurrences
            assertEquals(listOf(event.id),occurrences.active(0))
            (field(module,"generationGate") as GenerationGate).pause();release.countDown()
            val receipt=receipts.poll(3,TimeUnit.SECONDS)
            assertNotNull("Every accepted occurrence must receive a terminal receipt even during pause",receipt)
            assertEquals(event.id,receipt!!.id);assertTrue(receipt.complete);assertNotNull(receipt.error)
            assertTrue(occurrences.active(0).isEmpty())
        } finally { release.countDown();cleanup(module) }
    }
}
