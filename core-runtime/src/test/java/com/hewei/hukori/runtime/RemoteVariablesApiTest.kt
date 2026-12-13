package com.hewei.hukori.runtime

import com.hewei.hukori.model.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class RemoteVariablesApiTest {
    private fun <T> enter(owner:String="a",timeoutMs:Long=1000,block:()->T):T = VariableInvocation.enter(
        VariableInvocation.Frame(owner,0,RunToken().apply{deadlineNanos=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(timeoutMs)},Language.MVEL),block)
    @Test fun readsFreshAuthorityAndRejectsForeignParametersAndObjects() {
        var value=VariableValue("1",type=VariableType.INT64);val calls=AtomicInteger()
        val api=RemoteVariablesApi("a","a:trigger",{0}) { bytes ->
            val q=Wire.json.decodeFromString<VariableRequest>(bytes.toString(Charsets.UTF_8));calls.incrementAndGet()
            check(q.hookOwner=="a:trigger");check(q.owner.isEmpty() || q.owner=="a")
            Wire.json.encodeToString(VariableReply(mapOf(q.name to value),result=true)).toByteArray()
        }
        enter{assertEquals(1L,api.getGlobalVar("n"));value=value.copy(scalar="2");assertEquals(2L,api.getGlobalVar("n"))}
        assertEquals(2,calls.get())
        enter("b"){assertThrows(IllegalStateException::class.java){api.getCommandParam("n")}}
        assertEquals(2,calls.get())
        value=VariableValue(type=VariableType.OBJECT)
        enter{assertThrows(IllegalArgumentException::class.java){api.getGlobalVar("n")}}
    }
    @Test fun timeoutDoesNotRetryOrAllowReloadWhileTransportIsStillRunning() {
        val called=CountDownLatch(1);val release=CountDownLatch(1);val calls=AtomicInteger()
        val api=RemoteVariablesApi("a","hook",{0}){calls.incrementAndGet();called.countDown();release.await(2,TimeUnit.SECONDS);Wire.json.encodeToString(VariableReply(result=true)).toByteArray()}
        try {
            enter(timeoutMs=100){assertThrows(IllegalStateException::class.java){api.deleteGlobalVar("n")}}
            assertTrue(called.await(1,TimeUnit.SECONDS));assertEquals(1,calls.get());assertFalse(RemoteVariablesApi.canReload())
        }finally{release.countDown()}
    }
}
