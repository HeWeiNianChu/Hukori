package com.hewei.hukori.runtime

import org.junit.Assert.*
import org.junit.Test

/** The production policy -> accessibility -> native transaction, using owned input fixtures. */
class KeyReplayDeliveryTest {
    private class Event(val name:String,val down:Boolean,val up:Boolean,val time:Long,var released:Boolean=false)
    private class Port:KeyReplayDelivery.Port<Event> {
        val calls=ArrayList<String>()
        val owned=ArrayList<Event>()
        var user=true;var epoch=1L;var filtered=false
        var afterPolicy:()->Unit={};var afterFilter:()->Unit={};var injectFailure=false
        fun event(name:String,down:Boolean,up:Boolean,time:Long)=Event(name,down,up,time).also{owned.add(it)}
        override fun prepare(frame:KeyInputCapture.Frame<Event>,offset:Long)=event(frame.event.name,frame.event.down,frame.event.up,frame.time+offset)
        override fun state(event:Event)=KeyReplayDelivery.State(KeyReplayDelivery.Identity(1,0,25),event.down,event.up)
        override fun copy(event:Event)=event(event.name,event.down,event.up,event.time)
        override fun cancelled(event:Event)=event("cancel",false,true,event.time)
        override fun release(event:Event){check(!event.released){"double release"};event.released=true}
        override fun policy(event:Event,flags:Int):Int {calls.add("policy:${event.name}");afterPolicy();return 1}
        override fun filter(event:Event,flags:Int):Boolean {calls.add("filter:${event.name}");afterFilter();return !filtered}
        override fun inject(event:Event,flags:Int):Boolean {calls.add("inject:${event.name}");check(!injectFailure){"unknown_write"};return true}
        override fun filterEpoch()=epoch
        override fun currentUser()=user
        override fun clearProjection(){}
    }
    private fun frame(name:String,at:Long)=KeyInputCapture.Frame(Event(name,name=="down",name=="up",at),setOf(1L),at,0,true)
    @Test fun unclaimedPhysicalClickVisitsPolicyFilterAndNativeInOrderAndReleasesEverything(){
        val p=Port();val d=KeyReplayDelivery(p)
        d.send(frame("down",100),900){true};assertTrue(d.hasHeld())
        d.send(frame("up",150),900){true};assertFalse(d.hasHeld());d.balance()
        assertEquals(listOf("policy:down","filter:down","inject:down","policy:up","filter:up","inject:up"),p.calls)
        assertTrue(p.owned.all{it.released});assertTrue(p.owned.any{it.time==1000L})
    }
    @Test fun canceledAccessibilityOwnedDownReceivesOneCanceledRelease(){
        val p=Port();p.filtered=true;val d=KeyReplayDelivery(p)
        d.send(frame("down",100),0){true};d.balance();d.balance()
        assertEquals(listOf("policy:down","filter:down","policy:cancel","filter:cancel"),p.calls)
        assertFalse(d.hasHeld());assertTrue(p.owned.all{it.released})
    }
    @Test fun cancellationBetweenPolicyAndFilterBalancesOnlyTheEnteredPolicy(){
        val p=Port();val d=KeyReplayDelivery(p);var valid=true
        p.afterPolicy={valid=false};d.send(frame("down",100),0){valid};d.balance()
        assertEquals(listOf("policy:down","policy:cancel"),p.calls);assertTrue(p.owned.all{it.released})
    }
    @Test fun cancellationBetweenReleasePolicyAndFilterStillBalancesThePreviouslyDeliveredDown(){
        val p=Port();val d=KeyReplayDelivery(p);var valid=true
        d.send(frame("down",100),0){valid};p.afterPolicy={valid=false}
        d.send(frame("up",150),0){valid};assertTrue(d.hasHeld());d.balance()
        assertEquals(listOf("policy:down","filter:down","inject:down","policy:up","filter:cancel","inject:cancel"),p.calls)
        assertTrue(p.owned.all{it.released})
    }
    @Test fun userChangeMakesQueuedInputAndCleanupInert(){
        val p=Port();val d=KeyReplayDelivery(p)
        d.send(frame("down",100),0){true};p.user=false
        d.send(frame("up",150),0){true};d.balance()
        assertEquals(listOf("policy:down","filter:down","inject:down"),p.calls)
        assertFalse(d.hasHeld());assertTrue(p.owned.all{it.released})
    }
    @Test fun replacementFilterNeverGetsTheOldFiltersCancel(){
        val p=Port();p.filtered=true;val d=KeyReplayDelivery(p)
        d.send(frame("down",100),0){true};p.epoch++;d.balance()
        assertEquals(listOf("policy:down","filter:down","policy:cancel"),p.calls)
    }
    @Test fun unknownNativeWriteIsNeverRetriedAndOwnedStateIsBalancedOnce(){
        val p=Port();val d=KeyReplayDelivery(p);p.injectFailure=true
        assertThrows(IllegalStateException::class.java){d.send(frame("down",100),0){true}}
        p.injectFailure=false;d.balance();d.balance()
        assertEquals(1,p.calls.count{it=="inject:down"});assertEquals(1,p.calls.count{it=="inject:cancel"})
        assertTrue(p.owned.all{it.released})
    }
}
