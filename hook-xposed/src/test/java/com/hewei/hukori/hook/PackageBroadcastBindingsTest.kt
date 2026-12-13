package com.hewei.hukori.hook

import org.junit.Assert.*
import org.junit.Test

class PackageBroadcastBindingsTest {
    @Test fun legacyFinalCommitsWinOverTheirWrapperAndDistinctQueuesCanCoexist() {
        val old=PackageBroadcastContracts.routes.first {it.owner.endsWith("BroadcastQueueImpl") && it.methods.size==4}
        val wrapper=PackageBroadcastContracts.routes.first {it.owner==old.owner && it.methods.size==1}
        val modern=PackageBroadcastContracts.routes.last()
        val present=(old.methods+wrapper.methods+modern.methods).toSet()
        val selected=PackageBroadcastContracts.select(present::contains)
        assertEquals((old.methods+modern.methods).toSet(),selected.toSet())
        assertEquals(5,selected.size)
    }
    @Test fun partialLegacyQueueCannotSilentlyFallBackToItsWrapperOrAnotherQueue() {
        val old=PackageBroadcastContracts.routes.first()
        val modern=PackageBroadcastContracts.routes.last()
        val present=(old.methods.dropLast(1)+modern.methods).toSet()
        assertThrows(IllegalStateException::class.java){PackageBroadcastContracts.select(present::contains)}
        assertThrows(IllegalStateException::class.java){PackageBroadcastContracts.select {false}}
    }
    private data class Record(var time:Long=0,var name:String="test.app")
    @Test fun enqueueEarlyReturnFailureAndReplacementMissNeverPublish() {
        val seen=ArrayList<String>();val record=Record();val args=arrayOf<Any?>(record)
        val enqueue=PackageBroadcastObserver(false,{(it as Record).name},{(it as Record).time},seen::add)
        var state=enqueue.before(null,args)
        enqueue.after(null,args,state,null,null);assertTrue(seen.isEmpty())
        record.time=12;enqueue.after(null,args,state,null,IllegalStateException());assertTrue(seen.isEmpty())
        state=enqueue.before(null,args);record.name="later.app"
        enqueue.after(null,args,state,null,null);assertEquals(listOf("test.app"),seen)
        val replace=PackageBroadcastObserver(true,{(it as Record).name},{error("replacement uses its return value")},seen::add)
        state=replace.before(null,args)
        replace.after(null,args,state,null,null);assertEquals(1,seen.size)
        replace.after(null,args,state,Any(),null);assertEquals(listOf("test.app","later.app"),seen)
    }
    @Test fun cancelledAndRetiredCapturesCannotPublishIntoTheReplacementOwner() {
        var emitted=0;val scope=SourceEventScope({0},{1})
        val observer=scope.observer(PackageBroadcastObserver(false,{"event"},{1},{emitted++}))
        val args=arrayOf<Any?>(Record(1))
        val retired=observer.before(null,args);scope.invalidate()
        observer.after(null,args,retired,null,null);assertEquals(0,emitted)
        observer.cancelled(observer.before(null,args));assertEquals(0,emitted)
        val fresh=observer.before(null,args);observer.after(null,args,fresh,null,null);assertEquals(1,emitted)
    }
}
