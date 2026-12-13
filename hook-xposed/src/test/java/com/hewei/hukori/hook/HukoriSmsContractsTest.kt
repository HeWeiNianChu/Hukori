@file:Suppress("UNUSED_PARAMETER")
package com.hewei.hukori.hook

import com.hewei.hukori.runtime.HukoriMethodContracts
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HukoriSmsContractsTest {
    class Receipt
    open class Legacy {
        val calls=ArrayList<List<Any?>>()
        fun sendTextForSubscriber(sub:Int,pkg:String,address:String,sc:String?,body:String,sent:Receipt,delivery:Receipt?,persist:Boolean) {
            calls+=listOf(sub,pkg,address,sc,body,sent,delivery,persist)
        }
        fun sendMultipartTextForSubscriber(sub:Int,pkg:String,address:String,sc:String?,body:List<String>,sent:List<Receipt>,delivery:List<Receipt>?,persist:Boolean) {
            calls+=listOf(sub,pkg,address,sc,body,sent,delivery,persist)
        }
    }
    class Modern:Legacy() {
        var fail=false
        fun sendTextForSubscriber(sub:Int,pkg:String,tag:String?,address:String,sc:String?,body:String,sent:Receipt,delivery:Receipt?,persist:Boolean,id:Long) {
            calls+=listOf(sub,pkg,tag,address,sc,body,sent,delivery,persist,id);if(fail)error("submitted-reply-lost")
        }
        fun sendMultipartTextForSubscriber(sub:Int,pkg:String,tag:String?,address:String,sc:String?,body:List<String>,sent:List<Receipt>,delivery:List<Receipt>?,persist:Boolean,id:Long) {
            calls+=listOf(sub,pkg,tag,address,sc,body,sent,delivery,persist,id)
        }
    }
    class Wrong {
        fun sendTextForSubscriber(sub:Int,pkg:String,address:String,sc:String?,body:String,sent:Receipt,delivery:Receipt?,persist:Boolean)=true
    }
    @Test fun oldAndNewSingleMultipartKeepSubscriberAttributionAndPersistence() {
        for(target in listOf(Legacy(),Modern())) for(multipart in listOf(false,true)) {
            val route=HukoriSmsContracts.send(target.javaClass,Receipt::class.java,multipart)
            assertEquals(target is Modern,route.attribution)
            val body=if(multipart)listOf("one","two") else "one"
            val sent=if(multipart)listOf(Receipt(),Receipt()) else Receipt()
            val before=target.calls.size
            val args=route.arguments(19,"android","tag","fixture-address",body,sent)
            assertEquals(before,target.calls.size)
            HukoriMethodContracts.invoke(route.method,target,*args)
            val expected=if(target is Modern)listOf(19,"android","tag","fixture-address",null,body,sent,null,true,0L)
                else listOf(19,"android","fixture-address",null,body,sent,null,true)
            assertEquals(expected,target.calls.last());assertEquals(before+1,target.calls.size)
        }
    }
    @Test fun incompatibleReturnRejectsAndPostSubmissionErrorNeverSelectsLegacy() {
        assertThrows(NoSuchMethodException::class.java) { HukoriSmsContracts.send(Wrong::class.java,Receipt::class.java,false) }
        val target=Modern().apply { fail=true };val route=HukoriSmsContracts.send(target.javaClass,Receipt::class.java,false)
        val failure=assertThrows(IllegalStateException::class.java) {
            HukoriMethodContracts.invoke(route.method,target,*route.arguments(7,"android",null,"fixture","body",Receipt()))
        }
        assertEquals("submitted-reply-lost",failure.message);assertEquals(1,target.calls.size)
    }
    @Test fun cancellationDuringRegistrationOrSubmissionDoesNotReleaseResourcesUntilExit() {
        val released=ArrayList<Pair<Boolean,Throwable?>>()
        val completion=HukoriSmsCompletion { cancelled,error->released+=cancelled to error }
        completion.finish(cancelled=true)
        assertTrue(completion.terminal);assertFalse(completion.releasedFromSubmission);assertTrue(released.isEmpty())
        completion.finish(error=IllegalStateException("late-result"));completion.submissionExited()
        assertEquals(listOf(true to null),released)
        completion.finish();assertEquals(1,released.size)
    }
    @Test fun sentReceiptsAfterSubmissionAndConcurrentCancellationFinishExactlyOnce() {
        repeat(100) {
            val releases=AtomicInteger();val entered=CountDownLatch(1);val release=CountDownLatch(1)
            val completion=HukoriSmsCompletion { _,_->releases.incrementAndGet() }
            val worker=Thread { entered.countDown();assertTrue(release.await(3,TimeUnit.SECONDS));completion.submissionExited() }
            worker.start();assertTrue(entered.await(3,TimeUnit.SECONDS))
            completion.finish();release.countDown();completion.finish(cancelled=true);worker.join(3000)
            assertFalse(worker.isAlive);assertEquals(1,releases.get())
        }
        var calls=0;val after=HukoriSmsCompletion { _,_->calls++ }
        after.submissionExited();assertEquals(0,calls);after.finish();assertEquals(1,calls)
    }
}
