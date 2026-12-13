package com.hewei.hukori.data

import com.hewei.hukori.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference

class EditorCapabilityCaptureTest {
    private fun withOwner(port:EditorCapabilityCapture.Transport,events:MutableStateFlow<Any?>?=null,block:(EditorCapabilityCapture)->Unit) {
        val executor=Executors.newSingleThreadExecutor{Thread(it,"hukori-owned-editor-test")}
        val dispatcher=executor.asCoroutineDispatcher()
        val owner=EditorCapabilityCapture({port},dispatcher,events)
        try{block(owner)}finally{
            owner.close();runBlocking{withTimeout(5000){owner.awaitClosed()}}
            dispatcher.close();assertTrue(executor.awaitTermination(5,TimeUnit.SECONDS))
        }
    }
    @Test fun earlyCompletionWaitsForAndChecksTheStartReceipt() {
        val received=LinkedBlockingQueue<CapabilityCaptureResult>()
        val port=object:EditorCapabilityCapture.Transport {
            override fun start(request:CapabilityCaptureRequest,complete:(String,CapabilityCaptureResult)->Unit):String {
                complete("id",CapabilityCaptureResult("CAPTURED",uid="04AA"));return "id"
            }
            override fun cancel(id:String){fail("completed request is not a cancellation")}
        }
        withOwner(port){c->c.start(CapabilityCaptureRequest("NFC"),received::add);assertEquals("04AA",received.poll(5,TimeUnit.SECONDS)?.uid)}
    }
    @Test fun closingDuringStartCancelsLateReceiptAndNeverWritesAnEndedDraft() {
        val entered=CountDownLatch(1);val release=CountDownLatch(1);val cancelled=LinkedBlockingQueue<String>();val received=LinkedBlockingQueue<CapabilityCaptureResult>()
        val callback=AtomicReference<(String,CapabilityCaptureResult)->Unit>()
        val port=object:EditorCapabilityCapture.Transport {
            override fun start(request:CapabilityCaptureRequest,complete:(String,CapabilityCaptureResult)->Unit):String {
                callback.set(complete);entered.countDown();check(release.await(5,TimeUnit.SECONDS));return "late"
            }
            override fun cancel(id:String){cancelled.add(id)}
        }
        withOwner(port){c->
            try {
                c.start(CapabilityCaptureRequest("NFC"),received::add);assertTrue(entered.await(5,TimeUnit.SECONDS))
                c.close();callback.get().invoke("late",CapabilityCaptureResult("CAPTURED",uid="FF"));release.countDown()
                assertEquals("late",cancelled.poll(5,TimeUnit.SECONDS))
            } finally {release.countDown()}
        }
        assertNull(received.poll())
    }
    @Test fun binderDeathOrReplacementCancelsTheRequestWithoutPolling() {
        val events=MutableStateFlow<Any?>(Any());val started=CountDownLatch(1);val cancelled=LinkedBlockingQueue<String>();val received=LinkedBlockingQueue<CapabilityCaptureResult>()
        val callback=AtomicReference<(String,CapabilityCaptureResult)->Unit>()
        val port=object:EditorCapabilityCapture.Transport {
            override fun start(request:CapabilityCaptureRequest,complete:(String,CapabilityCaptureResult)->Unit):String {
                callback.set(complete);started.countDown();return "old-generation"
            }
            override fun cancel(id:String){cancelled.add(id)}
        }
        withOwner(port,events){c->
            c.start(CapabilityCaptureRequest("NFC"),received::add);assertTrue(started.await(5,TimeUnit.SECONDS))
            events.value=null
            assertEquals("old-generation",cancelled.poll(5,TimeUnit.SECONDS))
            val state=runBlocking{withTimeout(5000){c.state.first{!it.running && it.error.isNotEmpty()}}}
            assertTrue(state.error.contains("系统运行时"))
            callback.get().invoke("old-generation",CapabilityCaptureResult("CAPTURED",uid="AA"))
        }
        assertNull(received.poll())
    }
    @Test fun mismatchedReceiptAndFailedCaptureDoNotApplyData() {
        for(result in listOf("other" to CapabilityCaptureResult("CAPTURED",uid="AA"),"id" to CapabilityCaptureResult("FAILED",error="owned failure"))) {
            val received=LinkedBlockingQueue<CapabilityCaptureResult>()
            val port=object:EditorCapabilityCapture.Transport {
                override fun start(request:CapabilityCaptureRequest,complete:(String,CapabilityCaptureResult)->Unit):String {complete(result.first,result.second);return "id"}
                override fun cancel(id:String){}
            }
            withOwner(port){c->
                c.start(CapabilityCaptureRequest("NFC"),received::add)
                runBlocking{withTimeout(5000){c.state.first{!it.running && it.error.isNotEmpty()}}}
            }
            assertNull(received.poll())
        }
    }
}
